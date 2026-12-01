package com.mszlu.blog.service.ai;

import java.util.function.LongSupplier;

/**
 * agent 决策循环的刹车集合。一场对话一个实例，有状态，所以不是 Spring bean。
 *
 * <p>放在 service.ai 而不是某个具体 agent 的包下：刹车是 runtime 层的能力，
 * 跟"这次跑的是 Madeline 还是圆桌"无关。任何带循环的 agent 都该复用同一套。
 *
 * <p>为什么需要集中管理：agent 卡死是三种不同的病，只有步数上限这一味药治不了全部——
 * <ul>
 *   <li><b>挂住（hang）</b>：某次调用不返回，循环卡在第 2 步，永远到不了第 6 步的上限。
 *       药是<b>墙钟超时</b>，不是步数。</li>
 *   <li><b>空转（spin）</b>：每轮都很快返回、状态没变，步数照常消耗。
 *       药是<b>无进展检测</b>，它比步数上限更早发现，因为空转 2 轮可能只花了 300ms。</li>
 *   <li><b>死循环（loop）</b>：反复用同样的参数调同一个工具，步数会正常用完但结果毫无推进。
 *       药是<b>状态指纹去重</b>。</li>
 * </ul>
 *
 * <p>第四道是<b>token 预算</b>：步数相同但每步消耗可以差十倍（上下文膨胀），
 * 只数步数等于放任单次会话烧穿额度。
 *
 * <p>每种刹车触发后都返回不同的 {@link Termination}，因为卡死之后的可观测性
 * 比卡死本身更重要——只报"失败了"，下次还是不知道从哪修。
 */
public class AgentLoopGuard {

    /** 默认步数上限：与改造前的 MAX_STEPS 一致，避免行为突变 */
    public static final int DEFAULT_MAX_STEPS = 6;
    /** 默认墙钟上限：单轮决策 30s 读超时 + 重试余量，超过这个时间用户已经在怀疑页面挂了 */
    public static final long DEFAULT_DEADLINE_MS = 45_000L;
    /**
     * 默认 token 预算。
     *
     * <p>注意 token 是按<b>每轮完整上下文</b>累计的（模型按输入全量计费），
     * 所以第 1 步就消耗约 3.6k，6 步走满接近 26k。预算定在 39k：
     * 正常流程永远碰不到，而上下文膨胀（工具结果越长越回注）会在几步内撞线——
     * 那时正是应该停的时候。定太低（比如 12k）会把正常对话误杀在第 4 步。
     *
     * <p><b>为什么是 39000 而不是 30000</b>：这个常量原来是配着 {@code chars / 1.5} 那套估算定的。
     * 换成 {@link TokenEstimator}（CJK 1 字 1 token）之后，同一段提示词算出来是原来的 1.295 倍
     * ——这个比例是拿真实决策提示词量出来的：4256 字符里 3481 个非 ASCII，
     * 旧算法 2838 token，新算法 3675 token。所以 30_000 × 1.295 ≈ 38_850，取 39_000。
     * <b>换了尺子就必须按比例改阈值</b>，否则等于悄悄把刹车调紧了一档，
     * 而表面上只是"统一了估算方式"。{@code AgentLoopGuardTest#tokenBudgetCalibration}
     * 把这条比例钉住了。
     */
    public static final int DEFAULT_TOKEN_BUDGET = 39_000;

    /**
     * 终止原因。DONE 是正常收口，其余都是刹车；CLIENT_GONE 由调用方（SSE 写失败）判定。
     */
    public enum Termination {
        /** 还在跑 */
        RUNNING,
        /** 正常拿到 reply 退出 */
        DONE,
        /** 步数耗尽 */
        MAX_STEPS,
        /** 墙钟到点 */
        DEADLINE,
        /** token 预算耗尽 */
        BUDGET,
        /** 连续多轮状态无变化 */
        STAGNANT,
        /** 客户端断开 */
        CLIENT_GONE,
        /** 内部异常 */
        ERROR
    }

    private final String name;
    private final int maxSteps;
    private final long deadlineMs;
    private final int tokenBudget;
    /** 时间源：生产传 System::nanoTime，测试注入假时钟，避免用例真的等 45 秒 */
    private final LongSupplier nanoClock;

    private final long startedAt;
    private int steps;
    private int spentTokens;
    private String lastSignature;
    private int repeatedRounds;
    private Termination termination = Termination.RUNNING;

    public AgentLoopGuard(String name) {
        this(name, DEFAULT_MAX_STEPS, DEFAULT_DEADLINE_MS, DEFAULT_TOKEN_BUDGET, System::nanoTime);
    }

    /**
     * @param name        标识（用户 id 或会话 id），只用于日志归因
     * @param maxSteps    步数上限
     * @param deadlineMs  墙钟上限（毫秒，从构造时刻开始计时）
     * @param tokenBudget 累计 token 预算
     * @param nanoClock   纳秒时间源，测试注入假时钟
     */
    public AgentLoopGuard(String name, int maxSteps, long deadlineMs, int tokenBudget, LongSupplier nanoClock) {
        this.name = name;
        this.maxSteps = maxSteps;
        this.deadlineMs = deadlineMs;
        this.tokenBudget = tokenBudget;
        this.nanoClock = nanoClock;
        this.startedAt = nanoClock.getAsLong();
    }

    /**
     * 每轮开头调用，返回非 null 表示本轮不该再跑，调用方应立即退出循环。
     * 判断顺序固定为 墙钟 → 预算 → 步数，先查硬墙（时间不可回收）再查可回收的额度。
     */
    public Termination beforeStep() {
        if (elapsedMs() >= deadlineMs) {
            return stop(Termination.DEADLINE);
        }
        if (spentTokens >= tokenBudget) {
            return stop(Termination.BUDGET);
        }
        if (steps >= maxSteps) {
            return stop(Termination.MAX_STEPS);
        }
        return null;
    }

    /** 进入一轮，步数 +1。 */
    public void enterStep() {
        steps++;
    }

    /**
     * 记录本轮的状态指纹（动作 + 工具名 + 参数 + 工具返回摘要），返回"连续相同次数"。
     *
     * <p>返回 2 时调用方应<b>注入提示</b>（告诉模型"这个工具你已经用同样参数试过了"），
     * 返回 3 时才中断。直接杀太粗暴：多数情况下模型收到提示会自己换方案，
     * 这一步就是降级阶梯里最便宜的 L1。
     */
    public int recordSignature(String signature) {
        if (signature == null) {
            return repeatedRounds;
        }
        if (signature.equals(lastSignature)) {
            repeatedRounds++;
        } else {
            lastSignature = signature;
            repeatedRounds = 1;
        }
        return repeatedRounds;
    }

    /** 累计 token 消耗（调用方按字符数估算后上报）。 */
    public void recordUsage(int tokens) {
        if (tokens > 0) {
            spentTokens += tokens;
        }
    }

    /** 标记终止原因（幂等：首次设置后不再覆盖，保留第一个真实原因）。 */
    public Termination stop(Termination reason) {
        if (termination == Termination.RUNNING) {
            termination = reason;
        }
        return termination;
    }

    /** 是否已触发刹车。 */
    public boolean tripped() {
        return termination != Termination.RUNNING && termination != Termination.DONE;
    }

    public Termination termination() {
        return termination;
    }

    public int steps() {
        return steps;
    }

    public int spentTokens() {
        return spentTokens;
    }

    public long elapsedMs() {
        return (nanoClock.getAsLong() - startedAt) / 1_000_000L;
    }

    /** 墙钟剩余毫秒数（可能为负）。工具调用前用它判断"还够不够跑一次工具"。 */
    public long remainingMs() {
        return deadlineMs - elapsedMs();
    }

    public String name() {
        return name;
    }

    /**
     * token 粗估。委托给 {@link TokenEstimator}，不再自己算一遍。
     *
     * <p>原来这里用的是 {@code chars / 1.5}（不分语种，一律 1.5 字 1 token）。
     * 那个系数对中文勉强能看（中文实测约 0.7 token/字），对英文则高估 2.7 倍
     * （英文约 4 字符/token）——而评测记录用的是另一套分语种的算法。
     * 两套算法算同一段文本能差 1.5 倍，<b>预算判断和记账对不上账</b>。
     * 现在统一到 {@link TokenEstimator}，阈值按实测比例同步调整（见 {@link #DEFAULT_TOKEN_BUDGET}）。
     */
    public static int estimateTokens(String text) {
        return TokenEstimator.of(text);
    }

    /** 一行归因日志：终止原因 + 步数 + 耗时 + 估算 token。 */
    public String summary() {
        return "guard[" + name + "] reason=" + termination
                + " steps=" + steps + "/" + maxSteps
                + " elapsed=" + elapsedMs() + "ms/" + deadlineMs + "ms"
                + " tokens=" + spentTokens + "/" + tokenBudget;
    }
}
