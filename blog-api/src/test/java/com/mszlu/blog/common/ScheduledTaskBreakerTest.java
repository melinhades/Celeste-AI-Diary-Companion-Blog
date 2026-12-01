package com.mszlu.blog.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 定时任务失败熔断器的状态机回归。
 *
 * <p>这个类要证明的是三件事，对应三个真实后果：
 * <ul>
 *   <li>偶发失败<b>不该</b>熔断——否则一次网络抖动就把任务停了；</li>
 *   <li>持续失败<b>必须</b>停——否则一天重试 1440 次，日志刷满、故障被埋；</li>
 *   <li>停了<b>必须能自己回来</b>——永久降级等于功能下线。</li>
 * </ul>
 */
class ScheduledTaskBreakerTest {

    @Test
    void sporadicFailure_doesNotOpen() {
        ScheduledTaskBreaker b = new ScheduledTaskBreaker(3, 30);
        assertFalse(b.onFailure(), "第 1 次失败不切熔断");
        assertFalse(b.onFailure(), "第 2 次失败仍不切");
        assertFalse(b.isOpen());
        assertTrue(b.allowRun(), "未熔断时每次都应放行");
    }

    @Test
    void reachingThreshold_opens_andSignalsOnce() {
        ScheduledTaskBreaker b = new ScheduledTaskBreaker(3, 30);
        b.onFailure();
        b.onFailure();
        assertTrue(b.onFailure(), "刚好达到阈值的这一次要通知调用方打 ERROR");
        assertTrue(b.isOpen());

        // 熔断期间的后续失败不再返回 true，避免同一个错误反复刷 ERROR
        assertFalse(b.onFailure(), "熔断后的失败不应重复触发告警");
    }

    @Test
    void openBreaker_blocksMostRuns_butProbesPeriodically() {
        ScheduledTaskBreaker b = new ScheduledTaskBreaker(3, 30);
        for (int i = 0; i < 3; i++) {
            b.allowRun();
            b.onFailure();
        }
        assertTrue(b.isOpen());

        int allowed = 0;
        for (int i = 0; i < 100; i++) {
            if (b.allowRun()) {
                allowed++;
            }
        }
        // 100 次调度里每 30 次放行一次 → 3~4 次；关键是"绝大多数被拦"而不是精确值
        assertTrue(allowed >= 3 && allowed <= 4, "100 次调度只应放行 3~4 次探测，实际 " + allowed);
    }

    @Test
    void probeSuccess_recovers() {
        ScheduledTaskBreaker b = new ScheduledTaskBreaker(3, 5);
        for (int i = 0; i < 3; i++) {
            b.allowRun();
            b.onFailure();
        }
        assertTrue(b.isOpen());

        // 攒够 5 次调度才放行一次探测
        for (int i = 0; i < 4; i++) {
            assertFalse(b.allowRun());
        }
        assertTrue(b.allowRun(), "第 5 次应放行探测");

        assertTrue(b.onSuccess(), "探测成功要通知调用方打「已恢复」日志");
        assertFalse(b.isOpen(), "恢复后必须立刻回到正常节奏");
        assertEquals(0, b.consecutiveFailures());
        assertTrue(b.allowRun(), "恢复后每次调度都应放行——停在熔断态等于功能下线");
    }

    @Test
    void successAfterSporadicFailure_isNotARecovery() {
        ScheduledTaskBreaker b = new ScheduledTaskBreaker(3, 30);
        b.onFailure();
        b.onFailure();
        assertFalse(b.onSuccess(), "没进过熔断就不该报「已恢复」，否则日志里会出现莫名其妙的恢复记录");
        assertEquals(0, b.consecutiveFailures(), "成功必须清零计数，防「三天里断断续续失败三次」被误判为持续故障");
    }

    @Test
    void failureAfterSuccess_startsCountingFromZero() {
        ScheduledTaskBreaker b = new ScheduledTaskBreaker(3, 30);
        b.onFailure();
        b.onFailure();
        b.onSuccess();
        assertFalse(b.onFailure(), "恢复后重新从 1 计，不应继承旧计数");
        assertFalse(b.isOpen());
    }

    @Test
    void rejectsInvalidConfig() {
        assertThrows(IllegalArgumentException.class, () -> new ScheduledTaskBreaker(0, 30));
        assertThrows(IllegalArgumentException.class, () -> new ScheduledTaskBreaker(3, 0));
    }
}
