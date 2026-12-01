package com.mszlu.blog.service.ai;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * agent loop 四道刹车的回归。
 *
 * <p>这个类存在的理由：卡死问题在测试里没法"等它卡住"——
 * 45 秒的墙钟不可能真等，所以时间必须可注入（{@link AtomicLong} 假时钟）。
 * 断言的对象也不是"它没卡死"，而是<b>"它在哪一步、因为什么原因终止"</b>，
 * 也就是把可终止性当成一条不变量来测。
 */
class AgentLoopGuardTest {

    /** 可推进的假时钟（纳秒），避免用例真的等 45 秒 */
    private final AtomicLong clock = new AtomicLong(0);

    private AgentLoopGuard guard(int maxSteps, long deadlineMs, int tokenBudget) {
        return new AgentLoopGuard("test", maxSteps, deadlineMs, tokenBudget, clock::get);
    }

    // ================= ① 步数上限 =================

    @Test
    void maxSteps_tripsAtLimit() {
        AgentLoopGuard g = guard(3, 60_000, 100_000);
        for (int i = 0; i < 3; i++) {
            assertNull(g.beforeStep(), "第 " + (i + 1) + " 步应放行");
            g.enterStep();
        }
        assertEquals(AgentLoopGuard.Termination.MAX_STEPS, g.beforeStep());
        assertEquals(3, g.steps());
    }

    @Test
    void defaultMaxSteps_keepsLegacySixSteps() {
        // 改造前引擎写死 6 步，默认值必须一致，否则上线就是行为变更
        assertEquals(6, AgentLoopGuard.DEFAULT_MAX_STEPS);
        AgentLoopGuard g = new AgentLoopGuard("test");
        for (int i = 0; i < 6; i++) {
            assertNull(g.beforeStep(), "默认配置下前 6 步应放行");
            g.enterStep();
        }
        assertEquals(AgentLoopGuard.Termination.MAX_STEPS, g.beforeStep());
    }

    // ================= ② 墙钟超时 =================

    @Test
    void deadline_tripsEvenWhenStuckOnFirstStep() {
        // 核心场景：卡在第 1 步（某次调用不返回），永远到不了步数上限。
        // 只有墙钟能救——这正是"只加 maxSteps 治不了 hang"的可执行证明。
        AgentLoopGuard g = guard(6, 1_000, 100_000);
        g.enterStep();
        clock.set(1_500_000_000L);  // 推进 1.5 秒，超过 1 秒 deadline

        assertEquals(AgentLoopGuard.Termination.DEADLINE, g.beforeStep());
        assertEquals(1, g.steps(), "只走了 1 步就被墙钟拦下");
    }

    @Test
    void deadline_hasPriorityOverMaxSteps() {
        // 两个条件同时满足时，报时间到而不是步数到：时间是硬墙，不可回收
        AgentLoopGuard g = guard(1, 1_000, 100_000);
        g.enterStep();
        clock.set(2_000_000_000L);

        assertEquals(AgentLoopGuard.Termination.DEADLINE, g.beforeStep());
    }

    @Test
    void remainingMs_reflectsClock() {
        AgentLoopGuard g = guard(6, 45_000, 100_000);
        assertEquals(45_000, g.remainingMs());

        clock.set(40_000_000_000L);  // 40 秒
        assertEquals(5_000, g.remainingMs());

        clock.set(50_000_000_000L);  // 50 秒，已超
        assertTrue(g.remainingMs() < 0, "超时后剩余时间必须为负，调用方据此跳过工具");
    }

    // ================= ③ token 预算 =================

    @Test
    void budget_tripsWhenTokensExhausted() {
        AgentLoopGuard g = guard(6, 60_000, 1_000);
        g.recordUsage(600);
        assertNull(g.beforeStep());
        g.recordUsage(500);

        assertEquals(AgentLoopGuard.Termination.BUDGET, g.beforeStep());
        assertEquals(1_100, g.spentTokens());
    }

    @Test
    void recordUsage_ignoresNonPositive() {
        AgentLoopGuard g = guard(6, 60_000, 1_000);
        g.recordUsage(0);
        g.recordUsage(-50);
        assertEquals(0, g.spentTokens(), "空结果或负值不应计入预算");
    }

    // ================= ④ 无进展检测 =================

    @Test
    void recordSignature_countsConsecutiveRepeats() {
        AgentLoopGuard g = guard(6, 60_000, 100_000);

        assertEquals(1, g.recordSignature("polish:hello"), "首次出现计 1");
        assertEquals(2, g.recordSignature("polish:hello"), "第 2 次相同 → 调用方注入提示");
        assertEquals(3, g.recordSignature("polish:hello"), "第 3 次相同 → 调用方判定空转");
    }

    @Test
    void recordSignature_resetsOnChange() {
        AgentLoopGuard g = guard(6, 60_000, 100_000);
        g.recordSignature("a");
        g.recordSignature("a");
        assertEquals(1, g.recordSignature("b"), "换了方案就从 1 重新计");

        // 注意：a→b→a 不算连续重复，因为中间有变化。这也说明
        // 指纹只能抓"原地打转"，抓不到"两个状态来回震荡"——后者要靠步数上限兜。
        assertEquals(1, g.recordSignature("a"));
    }

    @Test
    void recordSignature_nullKeepsCurrentCount() {
        AgentLoopGuard g = guard(6, 60_000, 100_000);
        g.recordSignature("a");
        assertEquals(1, g.recordSignature(null), "无法取指纹时不应把计数清零");
    }

    // ================= 终止原因 =================

    @Test
    void stop_isIdempotent_keepsFirstReason() {
        AgentLoopGuard g = guard(6, 60_000, 100_000);
        assertEquals(AgentLoopGuard.Termination.DEADLINE, g.stop(AgentLoopGuard.Termination.DEADLINE));
        assertEquals(AgentLoopGuard.Termination.DEADLINE, g.stop(AgentLoopGuard.Termination.ERROR),
                "后续 stop 不应覆盖首个真实原因，否则日志归因会失真");
    }

    @Test
    void tripped_excludesNormalCompletion() {
        AgentLoopGuard g = guard(6, 60_000, 100_000);
        assertFalse(g.tripped(), "刚创建时未触发");
        g.stop(AgentLoopGuard.Termination.DONE);
        assertFalse(g.tripped(), "正常收口不算刹车，不该给用户发降级提示");

        AgentLoopGuard g2 = guard(6, 60_000, 100_000);
        g2.stop(AgentLoopGuard.Termination.STAGNANT);
        assertTrue(g2.tripped());
    }

    // ================= token 估算 =================

    @Test
    void estimateTokens_handlesBoundaries() {
        assertEquals(0, AgentLoopGuard.estimateTokens(null));
        assertEquals(0, AgentLoopGuard.estimateTokens(""));
        // 两个断言原来锁的是 chars/1.5 那套算法：3 字中文算 2 token、400 个英文算 267 token。
        // 前者低估 33%，后者高估 167% —— 英文按 1.5 字符/token 算，实际是 4 字符/token。
        // 统一到 TokenEstimator 之后按语种分档，这里改成真实档位。
        assertEquals(3, AgentLoopGuard.estimateTokens("你好啊"), "中文 1 字 1 token");
        assertEquals(100, AgentLoopGuard.estimateTokens("a".repeat(400)), "英文 4 字符 1 token");
        assertEquals(2, AgentLoopGuard.estimateTokens("abcdefgh"), "英文向上取整，不低估");
    }

    /**
     * 换估算方式之后，预算阈值必须同步按比例改，否则等于悄悄把刹车调紧。
     *
     * <p>这条用真实决策提示词的语种构成（4256 字符里 3481 个非 ASCII）做校准：
     * 旧算法 2838 token，新算法 3675 token，比例 1.295。
     * 所以 {@code DEFAULT_TOKEN_BUDGET} 从 30_000 提到 39_000，触发点基本不变。
     * 如果哪天有人再动估算方式却没动阈值，这条会红。
     */
    @Test
    void tokenBudgetCalibration_keepsTriggerPointAfterEstimatorChange() {
        StringBuilder sample = new StringBuilder();
        sample.append("x".repeat(775));
        sample.append("玛".repeat(3481));
        assertEquals(4256, sample.length(), "样本长度要和量比例时一致");
        assertEquals(3675, AgentLoopGuard.estimateTokens(sample.toString()),
                "新估算下这份样本是 3675 token");
        // 旧公式 chars/1.5 = 2838；换算到新估算的等价阈值：
        int equivalent = (int) Math.round(30_000 * (3675.0 / 2838.0));
        assertEquals(39_000, AgentLoopGuard.DEFAULT_TOKEN_BUDGET);
        assertTrue(Math.abs(equivalent - AgentLoopGuard.DEFAULT_TOKEN_BUDGET) <= 1_000,
                "实测等价阈值 " + equivalent + "，常量取 39000 应落在 ±1000 内");
    }

    @Test
    void summary_containsAttributionFields() {
        AgentLoopGuard g = guard(6, 1_000, 100_000);
        g.enterStep();
        clock.set(2_000_000_000L);
        g.beforeStep();

        String s = g.summary();
        // 卡死之后的可观测性比卡死本身更重要：只报"失败了"下次还是不知道从哪修
        assertTrue(s.contains("DEADLINE"), s);
        assertTrue(s.contains("steps=1/6"), s);
        assertTrue(s.contains("elapsed="), s);
    }
}
