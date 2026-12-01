package com.mszlu.blog.service.ai;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 断流续读缓冲。
 *
 * <p>这里最该被钉住的两条：
 * <ol>
 *   <li><b>续读拼接必须与一次性输出逐字相同</b>——多一帧少一帧都等于用户看到了错的正文；</li>
 *   <li><b>无法续读时必须明确说不可用</b>，而不是返回空帧列表，
 *       让客户端误以为「没有漏内容」。</li>
 * </ol>
 */
class SseReplayBufferTest {

    private static final String USER = "u1";
    private static final String SESSION = "s1";

    /** 可推进的假时钟，用来验证 5 分钟保留期而不真等 */
    private static final class FakeClock implements java.util.function.LongSupplier {
        private final AtomicLong now = new AtomicLong(1_000_000L);

        @Override
        public long getAsLong() {
            return now.get();
        }

        void advance(long ms) {
            now.addAndGet(ms);
        }
    }

    /** 按一轮真实的下发顺序写帧：先 emotion，再若干 delta，最后 done */
    private static StringBuilder writeTurn(SseReplayBuffer buffer, SseReplayBuffer.Turn turn, List<String> sentences) {
        buffer.record(turn, "emotion", "默认");
        StringBuilder text = new StringBuilder();
        for (String s : sentences) {
            buffer.record(turn, "delta", s);
            text.append(s);
        }
        buffer.record(turn, "done", "{\"len\":" + text.length() + "}");
        return text;
    }

    @Test
    void resumeAfterDisconnectRebuildsExactlyTheSameText() {
        // 核心用例：完整跑一轮拿到全文；另一轮在中途"断线"，续读后拼起来必须一字不差
        FakeClock clock = new FakeClock();
        SseReplayBuffer buffer = new SseReplayBuffer(clock);
        List<String> sentences = List.of("今天风很大。", "我有点冷。", "但还是想在外面多站一会儿。");

        // 完整的一轮（对照）
        SseReplayBuffer.Turn full = buffer.begin(USER, "full", 1);
        String expected = writeTurn(buffer, full, sentences).toString();
        buffer.finish(full);

        // 断流的一轮
        SseReplayBuffer.Turn broken = buffer.begin(USER, SESSION, 1);
        writeTurn(buffer, broken, sentences);
        buffer.finish(broken);

        // 客户端只收到了前 2 帧（emotion + 第一句），带 afterSeq=2 回来
        SseReplayBuffer.Replay replay = buffer.replay(USER, SESSION, 1, 2);

        assertTrue(replay.available());
        assertEquals(SseReplayBuffer.State.DONE, replay.state());

        StringBuilder rebuilt = new StringBuilder();
        for (SseReplayBuffer.Frame f : replay.frames()) {
            if ("delta".equals(f.event())) {
                rebuilt.append(f.data());
            }
        }
        // 已收到的第 2 帧（第一句）不应重复出现，剩下的必须补齐
        assertEquals("我有点冷。但还是想在外面多站一会儿。", rebuilt.toString());
        assertEquals(expected.length(), "今天风很大。".length() + rebuilt.length(),
                "已收部分 + 续读部分必须等于完整正文");
    }

    @Test
    void replayFromZeroReturnsWholeTurnInOrder() {
        SseReplayBuffer buffer = new SseReplayBuffer(new FakeClock());
        SseReplayBuffer.Turn turn = buffer.begin(USER, SESSION, 1);
        List<String> sentences = List.of("第一句。", "第二句。", "第三句。");
        writeTurn(buffer, turn, sentences);
        buffer.finish(turn);

        SseReplayBuffer.Replay replay = buffer.replay(USER, SESSION, 1, 0);

        assertEquals(5, replay.frames().size(), "emotion + 3 delta + done");
        assertEquals("emotion", replay.frames().get(0).event());
        assertEquals("第二句。", replay.frames().get(2).data());
        assertEquals("done", replay.frames().get(4).event());
        for (int i = 0; i < replay.frames().size(); i++) {
            assertEquals(i + 1, replay.frames().get(i).seq(), "seq 必须从 1 开始连续，客户端靠它定位缺口");
        }
    }

    @Test
    void unknownSessionIsExplicitlyUnavailable() {
        // 关键：不是返回空帧，而是明确 NONE + 原因
        SseReplayBuffer.Replay replay = new SseReplayBuffer(new FakeClock()).replay(USER, "never-started", 1, 0);

        assertFalse(replay.available());
        assertEquals(SseReplayBuffer.State.NONE, replay.state());
        assertTrue(replay.reason().contains("没有这轮"), replay.reason());
        assertTrue(replay.frames().isEmpty());
    }

    @Test
    void expiredTurnIsUnavailable() {
        FakeClock clock = new FakeClock();
        SseReplayBuffer buffer = new SseReplayBuffer(clock);
        SseReplayBuffer.Turn turn = buffer.begin(USER, SESSION, 1);
        buffer.record(turn, "delta", "内容。");
        buffer.finish(turn);

        clock.advance(SseReplayBuffer.RETENTION_MS - 1);
        assertTrue(buffer.replay(USER, SESSION, 1, 0).available(), "保留期内还能续读");

        clock.advance(2);
        SseReplayBuffer.Replay late = buffer.replay(USER, SESSION, 1, 0);
        assertFalse(late.available());
        assertTrue(late.reason().contains("过期"), late.reason());
    }

    @Test
    void crossTurnResumeIsRejected() {
        // 同一 session 的下一轮会把 seq 从 1 重新开始。
        // 客户端若拿着上一轮的 afterSeq 来续传，拼出来就是两块不同回复的碎片
        SseReplayBuffer buffer = new SseReplayBuffer(new FakeClock());
        SseReplayBuffer.Turn first = buffer.begin(USER, SESSION, 1);
        buffer.record(first, "delta", "上一轮的正文。");
        buffer.finish(first);

        SseReplayBuffer.Turn second = buffer.begin(USER, SESSION, 2);
        buffer.record(second, "delta", "这一轮的正文。");

        SseReplayBuffer.Replay stale = buffer.replay(USER, SESSION, 1, 1);
        assertFalse(stale.available(), "跨轮续读必须被拒绝");
        assertTrue(stale.reason().contains("轮次已变化"), stale.reason());
        assertEquals(2, stale.turnId(), "要把当前轮次告诉客户端，它才知道该重新拉");

        // 带对轮次就能读
        assertTrue(buffer.replay(USER, SESSION, 2, 0).available());
    }

    @Test
    void liveTurnReportsLive() {
        SseReplayBuffer buffer = new SseReplayBuffer(new FakeClock());
        SseReplayBuffer.Turn turn = buffer.begin(USER, SESSION, 1);
        buffer.record(turn, "delta", "还在写。");

        SseReplayBuffer.Replay replay = buffer.replay(USER, SESSION, 1, 0);
        assertEquals(SseReplayBuffer.State.LIVE, replay.state(), "流还没结束，客户端应继续等下一帧而不是收尾");
        assertNull(replay.reason());
    }

    @Test
    void differentUsersWithSameSessionIdDoNotLeak() {
        // sessionId 由前端生成，两个用户撞上同一个字符串完全可能
        SseReplayBuffer buffer = new SseReplayBuffer(new FakeClock());
        SseReplayBuffer.Turn mine = buffer.begin("alice", SESSION, 1);
        buffer.record(mine, "delta", "我的私密日记反馈。");

        SseReplayBuffer.Replay other = buffer.replay("bob", SESSION, 1, 0);
        assertFalse(other.available(), "别人的会话必须读不到");
        assertTrue(buffer.replay("alice", SESSION, 1, 0).available());
    }

    @Test
    void framesDroppedByCapacityMakeResumeUnavailable() {
        SseReplayBuffer buffer = new SseReplayBuffer(new FakeClock());
        SseReplayBuffer.Turn turn = buffer.begin(USER, SESSION, 1);
        for (int i = 0; i < SseReplayBuffer.MAX_FRAMES_PER_TURN + 10; i++) {
            buffer.record(turn, "delta", "句" + i);
        }

        // 客户端说「我收到第 3 帧」，可那帧早被挤掉了：给它部分帧会让人以为接上了
        SseReplayBuffer.Replay gap = buffer.replay(USER, SESSION, 1, 3);
        assertFalse(gap.available());
        assertTrue(gap.reason().contains("已被丢弃"), gap.reason());

        // 位置在窗口内则可以继续
        SseReplayBuffer.Replay ok = buffer.replay(USER, SESSION, 1, 20);
        assertTrue(ok.available());
        assertEquals(SseReplayBuffer.MAX_FRAMES_PER_TURN + 10, ok.nextSeq());
    }

    @Test
    void abandonClearsFrames() {
        // 503 场景：响应被 reset 成 JSON，已下发的半截正文和最终落库内容不一致，
        // 此时补发半截会让用户看到一段没说完也没保存的话
        SseReplayBuffer buffer = new SseReplayBuffer(new FakeClock());
        SseReplayBuffer.Turn turn = buffer.begin(USER, SESSION, 1);
        buffer.record(turn, "delta", "说了一半……");
        buffer.abandon(turn);

        SseReplayBuffer.Replay replay = buffer.replay(USER, SESSION, 1, 0);
        assertEquals(SseReplayBuffer.State.DONE, replay.state());
        assertTrue(replay.frames().isEmpty(), "作废后不能再补发半截");
    }

    @Test
    void lateFrameFromPreviousTurnIsIgnored() {
        SseReplayBuffer buffer = new SseReplayBuffer(new FakeClock());
        SseReplayBuffer.Turn old = buffer.begin(USER, SESSION, 1);
        buffer.record(old, "delta", "旧轮。");

        buffer.begin(USER, SESSION, 2);
        int seq = buffer.record(old, "delta", "迟到的旧轮帧");

        assertEquals(0, seq, "换轮之后旧句柄写不进新一轮，否则新一轮正文里会混进上一轮的话");
    }

    @Test
    void afterSeqAtTailReturnsEmptyButCorrectNextSeq() {
        SseReplayBuffer buffer = new SseReplayBuffer(new FakeClock());
        SseReplayBuffer.Turn turn = buffer.begin(USER, SESSION, 1);
        buffer.record(turn, "delta", "只有一句。");
        buffer.record(turn, "done", "{}");
        buffer.finish(turn);

        SseReplayBuffer.Replay replay = buffer.replay(USER, SESSION, 1, 2);
        assertTrue(replay.available(), "已经收全了也仍然可用，客户端据此收尾");
        assertTrue(replay.frames().isEmpty());
        assertEquals(2, replay.nextSeq());
    }

    @Test
    void nullSessionIsUnavailable() {
        SseReplayBuffer.Replay replay = new SseReplayBuffer(new FakeClock()).replay(USER, null, 1, 0);
        assertFalse(replay.available());
        assertTrue(replay.reason().contains("sessionId"), replay.reason());
    }
}
