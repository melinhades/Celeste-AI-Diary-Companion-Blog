package com.mszlu.blog.common;

/**
 * 定时任务的失败熔断器。
 *
 * <p>解决的是一类很隐蔽的问题：{@code @Scheduled} 的触发频率是固定的，<b>不因失败改变</b>。
 * 一个永久性故障（比如表不存在、配置写错）会让同一段代码按调度频率一直重试：
 * 每分钟一次就是一天 1440 次，日志被同一个错误刷满，而告警规则通常只盯 ERROR 级别，
 * 被 catch 成 WARN 的失败永远不会响。结果就是"任务看起来在跑、其实每次都失败"。
 *
 * <p>三个动作，缺一不可：
 * <ol>
 *   <li><b>连续失败到阈值就切熔断</b>——区分"偶发抖动"和"持续性故障"，
 *       后者继续高频重试没有意义；</li>
 *   <li><b>熔断期间稀疏探测</b>——不是永久下线。永久降级等于功能消失，
 *       故障修好后必须能自己回来；</li>
 *   <li><b>成功即重置</b>——并且通知调用方打一条"已恢复"，否则你不知道它是什么时候好起来的。</li>
 * </ol>
 *
 * <p>刻意做成纯计数、不读时钟：调度频率本身就是时间基准，
 * 也因此不需要注入假时钟就能把状态机测干净。
 */
public final class ScheduledTaskBreaker {

    private final int threshold;
    private final int probeInterval;
    private int consecutiveFailures;
    private int probes;

    /**
     * @param threshold     连续失败多少次判定为持续性故障
     * @param probeInterval 熔断后每多少次调度放行一次探测（调度是每分钟一次时，30 即约半小时）
     */
    public ScheduledTaskBreaker(int threshold, int probeInterval) {
        if (threshold < 1) {
            throw new IllegalArgumentException("threshold 必须 >= 1");
        }
        if (probeInterval < 1) {
            throw new IllegalArgumentException("probeInterval 必须 >= 1");
        }
        this.threshold = threshold;
        this.probeInterval = probeInterval;
    }

    /** 本次调度是否应该真正执行。 */
    public boolean allowRun() {
        if (consecutiveFailures < threshold) {
            return true;
        }
        // 熔断中：攒够 probeInterval 次调度才放行一次，避免"修好了永远不重试"
        probes++;
        if (probes >= probeInterval) {
            probes = 0;
            return true;
        }
        return false;
    }

    /**
     * 记录一次失败。
     *
     * @return true 表示<b>刚好在这一刻</b>切入熔断，调用方应打一次 ERROR（让告警能抓到）；
     *         熔断期间的后续失败返回 false，避免同一个错误反复刷 ERROR。
     */
    public boolean onFailure() {
        consecutiveFailures++;
        return consecutiveFailures == threshold;
    }

    /**
     * 记录一次成功。
     *
     * @return true 表示刚从熔断状态恢复，调用方可以打一条"已恢复"
     */
    public boolean onSuccess() {
        boolean recovered = consecutiveFailures >= threshold;
        consecutiveFailures = 0;
        probes = 0;
        return recovered;
    }

    public int consecutiveFailures() {
        return consecutiveFailures;
    }

    public boolean isOpen() {
        return consecutiveFailures >= threshold;
    }
}
