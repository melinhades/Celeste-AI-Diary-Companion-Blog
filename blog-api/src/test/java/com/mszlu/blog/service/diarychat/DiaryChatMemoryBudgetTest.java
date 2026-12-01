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
}
