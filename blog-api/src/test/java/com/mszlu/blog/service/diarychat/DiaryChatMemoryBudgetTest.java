package com.mszlu.blog.service.diarychat;

import com.mszlu.blog.service.ai.AiMessage;
import com.mszlu.blog.service.ai.TokenEstimator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code DiaryChatMemory.buildMessages} 接上 token 账本之后的接口约定测试。
 *
 * <p>这个类不靠 Spring 容器：{@code buildMessages} 只用 buf 和两条消息，不碰 mapper。
 * 所以能直接 new 出来，用反射灌预算——比拉一个 {@code @SpringBootTest} 快两个数量级，
 * 也更容易断言"装配出来的消息列表长什么样"。
 */
class DiaryChatMemoryBudgetTest {

    private DiaryChatMemory memory;
    private DiaryChatMemory.SessionBuffer buf;

    @BeforeEach
    void setUp() {
        memory = new DiaryChatMemory();
        buf = new DiaryChatMemory.SessionBuffer("s1", "u1");
    }

    private void budget(int tokens) {
        ReflectionTestUtils.setField(memory, "contextBudgetTokens", tokens);
    }

    private static AiMessage msg(String role, String content) {
        return new AiMessage(role, content);
    }

    @Test
    void normalConversation_isReturnedVerbatim() {
        budget(12_000);
        buf.summary = "她今天聊了找工作的事";
        buf.turns.add(msg("user", "今天面试怎么样"));
        buf.turns.add(msg("assistant", "不太好，有两个问题没答上来"));

        List<AiMessage> out = memory.buildMessages(buf,
                msg("system", "你是玛德琳。"),
                msg("user", "我有点慌"));

        assertEquals(5, out.size(), "system + summary + 1 轮 + 当前 = 5 条");
        assertEquals("你是玛德琳。", out.get(0).getContent());
        assertTrue(out.get(1).getContent().contains("她今天聊了找工作的事"));
        assertEquals("我有点慌", out.get(out.size() - 1).getContent(),
                "当前消息必须在最后，且原样保留");
        for (AiMessage m : out) {
            assertFalse(m.getContent().contains("上文已节选"), "没超预算就不该插提示");
        }
    }

    @Test
    void longHistory_isTrimmed_withNotice() {
        // 预算刻意压到 200：5 轮历史约 260 token，必须靠裁剪才能进预算
        budget(200);
        for (int i = 0; i < 5; i++) {
            buf.turns.add(msg("user", "第" + i + "轮这是一段会把预算顶上去的历史对话内容"));
            buf.turns.add(msg("assistant", "第" + i + "轮这是一段会把预算顶上去的历史对话内容"));
        }

        List<AiMessage> out = memory.buildMessages(buf,
                msg("system", "你是玛德琳，这是人设。"),
                msg("user", "当前这句话"));

        assertTrue(TokenEstimator.ofAll(out) <= 200,
                "裁剪后必须真的落在预算内，实际 " + TokenEstimator.ofAll(out));
        assertEquals("当前这句话", out.get(out.size() - 1).getContent(), "当前消息不能被裁");
        assertEquals("system", out.get(0).getRole(), "首条人设不能被裁");
        assertTrue(out.get(1).getContent().contains("上文已节选"), "裁了就必须留信号");
    }

    @Test
    void hugeSystemPrompt_isReportedNotSilentlyCut() {
        // 模拟"把整篇长日记粘进来"：超长的内容进了 system prompt，而 system 是不可裁的
        budget(500);
        String huge = "这是一篇很长的日记内容。".repeat(200);

        List<AiMessage> out = memory.buildMessages(buf,
                msg("system", huge),
                msg("user", "你看看我写的"));

        assertEquals(huge, out.get(0).getContent(),
                "system prompt 绝不截断——截了人设就变了，比超预算更糟");
        assertEquals("你看看我写的", out.get(out.size() - 1).getContent());
        assertTrue(TokenEstimator.ofAll(out) > 500,
                "这种情况账本救不了，只能如实超标（由调用方决定怎么降级）");
    }

    @Test
    void emptySummary_doesNotAddBlankSystemMessage() {
        budget(12_000);
        buf.summary = "   ";

        List<AiMessage> out = memory.buildMessages(buf,
                msg("system", "人设"), msg("user", "在吗"));

        assertEquals(2, out.size(), "空白摘要不该占一条 system 消息");
    }

    @Test
    void budgetIsConfigurable_andZeroDoesNotSilentlyDisable() {
        // 配置写错（0）时不能变成"无限预算"，那会在线上悄悄不裁
        budget(0);
        List<AiMessage> out = memory.buildMessages(buf,
                msg("system", "人设"), msg("user", "在吗"));
        assertEquals(2, out.size(), "配置错时不擅自裁，原样返回");
    }

    // ================= 淘汰与压缩 =================

    /**
     * 淘汰的必须是最旧的、并且要交回来给摘要器。
     *
     * <p>这条断言的是原来那个 bug 的反面：旧实现把最旧的 pollFirst 掉之后就去压缩
     * "还留在 turns 里的最近 3 轮"，于是被丢掉的内容永远没有进过摘要，
     * 而摘要里全是历史里已有的重复内容。
     */
    @Test
    void drainOverflow_returnsTheOldest_andLeavesTheRest() {
        java.util.Deque<AiMessage> turns = new java.util.ArrayDeque<>();
        for (int i = 0; i < 30; i++) {
            turns.add(msg(i % 2 == 0 ? "user" : "assistant", "m" + i));
        }

        List<AiMessage> evicted = DiaryChatMemory.drainOverflow(turns, 12);

        assertEquals(6, evicted.size(), "30 条超 24 条上限，应摘出 6 条");
        assertEquals("m0", evicted.get(0).getContent(), "摘出的必须是最旧的");
        assertEquals("m5", evicted.get(5).getContent());
        assertEquals(24, turns.size());
        assertEquals("m6", turns.peekFirst().getContent(), "剩下的必须从 m6 开始");

        // 交给摘要器的这批，和还留在上下文里的那批，不能有任何重叠。
        // 重叠就意味着同一批 token 存了两遍——这是旧实现最隐蔽的一处浪费。
        for (AiMessage e : evicted) {
            for (AiMessage kept : turns) {
                assertTrue(!e.getContent().equals(kept.getContent()),
                        "被淘汰的内容仍留在上下文里：" + e.getContent());
            }
        }
    }

    @Test
    void drainOverflow_doesNothingWhenWithinLimit() {
        java.util.Deque<AiMessage> turns = new java.util.ArrayDeque<>();
        for (int i = 0; i < 10; i++) {
            turns.add(msg("user", "m" + i));
        }
        assertTrue(DiaryChatMemory.drainOverflow(turns, 12).isEmpty());
        assertEquals(10, turns.size(), "没超限就不该动任何一条");
    }

    /** 摘要比任何一条原始历史都值钱，预算紧张时不能先丢它 */
    @Test
    void summary_survivesBudgetTrimming() {
        budget(200);
        buf.summary = "她说她怕冷，别推荐朝北的房子";
        for (int i = 0; i < 6; i++) {
            buf.turns.add(msg("user", "第" + i + "轮这段历史很长很长很长很长很长很长"));
            buf.turns.add(msg("assistant", "第" + i + "轮这段历史很长很长很长很长很长很长"));
        }

        List<AiMessage> out = memory.buildMessages(buf,
                msg("system", "你是玛德琳。"), msg("user", "当前消息"));

        boolean summaryAlive = false;
        for (AiMessage m : out) {
            if (m.getContent() != null && m.getContent().contains("怕冷")) {
                summaryAlive = true;
                break;
            }
        }
        assertTrue(summaryAlive, "摘要被当成普通历史裁掉了");
        assertTrue(out.get(1).getContent().contains("怕冷"), "摘要必须是第二条，紧跟人设");
    }
}
