package com.mszlu.blog.service.ai;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 外部镜像接入后的语义回归：本地记录丢失时补发、轮次不匹配时不补、
 * 半成品轮次不写镜像、不同用户不串内容。
 */
class SseReplayMirrorTest {

    private static final String USER = "alice";
    private static final String SESSION = "s1";

    /** 用内存 Map 模拟外部存储，避免测试依赖 Redis */
    private static final class FakeMirror implements SseReplayMirror {
        private final Map<String, SseReplaySnapshot> store = new HashMap<>();

        @Override
        public void save(String userId, String sessionId, SseReplaySnapshot snapshot) {
            store.put(userId + '\u0000' + sessionId, snapshot);
        }

        @Override
        public SseReplaySnapshot load(String userId, String sessionId) {
            return store.get(userId + '\u0000' + sessionId);
        }

        @Override
        public void remove(String userId, String sessionId) {
            store.remove(userId + '\u0000' + sessionId);
        }
    }

    private SseReplayBuffer buffer;
    private FakeMirror mirror;

    @BeforeEach
    void setUp() {
        buffer = new SseReplayBuffer();
        mirror = new FakeMirror();
        buffer.setMirror(mirror);
    }

    @Test
    @DisplayName("一轮结束后，本地记录被清掉仍能从镜像补发完整内容")
    void completedTurnSurvivesLocalLoss() {
        SseReplayBuffer.Turn turn = buffer.begin(USER, SESSION, 1);
        buffer.record(turn, "delta", "今天风很大。");
        buffer.record(turn, "delta", "但我还是想出去。");
        buffer.record(turn, "done", "{}");
        buffer.finish(turn);

        // 模拟实例重启：新 buffer 只有镜像，没有任何本地 slot
        SseReplayBuffer restarted = new SseReplayBuffer();
        restarted.setMirror(mirror);
        SseReplayBuffer.Replay replay = restarted.replay(USER, SESSION, 1, 0);

        assertTrue(replay.available());
        assertEquals(SseReplayBuffer.State.DONE, replay.state());
        StringBuilder text = new StringBuilder();
        for (SseReplayBuffer.Frame f : replay.frames()) {
            if ("delta".equals(f.event())) {
                text.append(f.data());
            }
        }
        assertEquals("今天风很大。但我还是想出去。", text.toString());
        assertEquals(3, replay.nextSeq());
    }

    @Test
    @DisplayName("镜像路径同样拒绝跨轮续读，不能把两轮拼成一段")
    void mirrorRejectsCrossTurnResume() {
        SseReplayBuffer.Turn turn = buffer.begin(USER, SESSION, 7);
        buffer.record(turn, "delta", "第七轮");
        buffer.finish(turn);

        SseReplayBuffer restarted = new SseReplayBuffer();
        restarted.setMirror(mirror);
        SseReplayBuffer.Replay replay = restarted.replay(USER, SESSION, 6, 0);

        assertFalse(replay.available());
        assertTrue(replay.reason().contains("轮次已变化"));
        assertEquals(7, replay.turnId());
    }

    @Test
    @DisplayName("未结束的轮次不写镜像：LIVE 阶段仍只走进程内缓冲")
    void liveTurnIsNotMirrored() {
        SseReplayBuffer.Turn turn = buffer.begin(USER, SESSION, 1);
        buffer.record(turn, "delta", "还没说完");

        SseReplayBuffer restarted = new SseReplayBuffer();
        restarted.setMirror(mirror);
        assertFalse(restarted.replay(USER, SESSION, 1, 0).available());
        assertTrue(buffer.replay(USER, SESSION, 1, 0).available(), "本地 LIVE 仍可续读");
        assertEquals(SseReplayBuffer.State.LIVE, buffer.replay(USER, SESSION, 1, 0).state());
    }

    @Test
    @DisplayName("abandon 会清掉镜像：半截失败回复不能被补发出去")
    void abandonRemovesMirror() {
        SseReplayBuffer.Turn first = buffer.begin(USER, SESSION, 1);
        buffer.record(first, "delta", "完整的上一轮");
        buffer.finish(first);

        SseReplayBuffer.Turn second = buffer.begin(USER, SESSION, 2);
        buffer.record(second, "delta", "这轮失败了");
        buffer.abandon(second);

        SseReplayBuffer restarted = new SseReplayBuffer();
        restarted.setMirror(mirror);
        assertFalse(restarted.replay(USER, SESSION, 2, 0).available());
        assertFalse(restarted.replay(USER, SESSION, 1, 0).available(),
                "新一轮 begin/abandon 后旧快照也该作废，避免拿到过期内容");
    }

    @Test
    @DisplayName("按 afterSeq 增量补发，不重复已收到的帧")
    void mirrorHonoursAfterSeq() {
        SseReplayBuffer.Turn turn = buffer.begin(USER, SESSION, 1);
        buffer.record(turn, "delta", "第一句");
        buffer.record(turn, "delta", "第二句");
        buffer.record(turn, "done", "{}");
        buffer.finish(turn);

        SseReplayBuffer restarted = new SseReplayBuffer();
        restarted.setMirror(mirror);
        SseReplayBuffer.Replay replay = restarted.replay(USER, SESSION, 1, 1);

        assertTrue(replay.available());
        assertEquals(2, replay.frames().size());
        assertEquals("第二句", replay.frames().get(0).data());
    }

    @Test
    @DisplayName("另一个用户拿不到镜像内容：键必须带 userId")
    void mirrorIsUserScoped() {
        SseReplayBuffer.Turn turn = buffer.begin(USER, SESSION, 1);
        buffer.record(turn, "delta", "alice 的私密日记");
        buffer.finish(turn);

        SseReplayBuffer restarted = new SseReplayBuffer();
        restarted.setMirror(mirror);
        assertFalse(restarted.replay("bob", SESSION, 1, 0).available());
        assertTrue(restarted.replay(USER, SESSION, 1, 0).available());
    }

    @Test
    @DisplayName("没配镜像时行为与改造前完全一致")
    void noMirrorKeepsOriginalBehaviour() {
        SseReplayBuffer plain = new SseReplayBuffer();
        SseReplayBuffer.Turn turn = plain.begin(USER, SESSION, 1);
        plain.record(turn, "delta", "内容");
        plain.finish(turn);

        assertTrue(plain.replay(USER, SESSION, 1, 0).available());
        SseReplayBuffer restarted = new SseReplayBuffer();
        assertFalse(restarted.replay(USER, SESSION, 1, 0).available());
        assertTrue(restarted.replay(USER, SESSION, 1, 0).reason().contains("没有这轮"));
    }
}
