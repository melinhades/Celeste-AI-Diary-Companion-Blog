package com.mszlu.blog.service.ai.madeline;

import com.alibaba.fastjson.JSONObject;
import com.mszlu.blog.dao.pojo.SysUser;
import com.mszlu.blog.service.ai.AgentLoopGuard;
import com.mszlu.blog.service.ai.AiClient;
import com.mszlu.blog.utils.UserThreadLocal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * agent 决策循环的降级与刹车行为回归。
 *
 * <p>测这类问题的关键：「卡死」在用例里是没法等出来的，所以要构造<b>桩工具</b>
 * 让它在有限步内必然触发每一种刹车，然后断言——
 * <ul>
 *   <li>它在多少步内终止</li>
 *   <li>终止原因对不对</li>
 *   <li>用户有没有被告知（静默降级是最差的一种）</li>
 *   <li>终止之后是否还有一段可用的回复</li>
 * </ul>
 * 这也是 agent 测试与接口测试最大的区别：断言的不是"返回值等于多少"，
 * 而是"性质是否成立"——比如「无论桩怎么坏，调用次数不超过 N，且必有正文」。
 */
class MadelineAgentEngineTest {

    private AiClient aiClient;
    private PolishTextTool polishTextTool;
    private MadelineAgentEngine engine;

    /** 一个格式合法的润色工具结果 */
    private static final String TOOL_OK =
            "{\"polished\":\"改好了的文本\",\"issues\":[\"口语太多\"],\"changeNote\":\"收紧了语气\"}";

    /** 模型反复要求调同一个工具、参数完全一致——空转的标准形态 */
    private static final String DECISION_TOOL =
            "{\"action\":\"tool\",\"tool\":\"polishText\",\"args\":{\"text\":\"这是一段足够长的待润色文字\"},\"say\":\"我看一下\"}";

    /** 模型决定开口 */
    private static final String DECISION_REPLY =
            "{\"action\":\"reply\",\"plan\":\"说点轻松的\",\"mood\":\"平静\"}";

    @BeforeEach
    void setUp() {
        aiClient = mock(AiClient.class);
        polishTextTool = mock(PolishTextTool.class);
        engine = new MadelineAgentEngine();
        ReflectionTestUtils.setField(engine, "aiClient", aiClient);
        ReflectionTestUtils.setField(engine, "polishTextTool", polishTextTool);

        SysUser user = new SysUser();
        user.setId("u-1");
        UserThreadLocal.put(user);

        // 终态流式：把正文回调一次，模拟正常出字
        when(aiClient.streamChat(anyList(), any())).thenAnswer(inv -> {
            @SuppressWarnings("unchecked")
            Consumer<String> cb = (Consumer<String>) inv.getArgument(1);
            cb.accept("嗯，我在。");
            return "嗯，我在。";
        });
    }

    @AfterEach
    void tearDown() {
        UserThreadLocal.remove();
    }

    /** 读 SSE 响应正文（getContentAsString 声明了受检异常，统一在这里收口） */
    private static String text(MockHttpServletResponse resp) {
        try {
            return resp.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("读取响应正文失败", e);
        }
    }

    // ================= 任务路由：不该进循环的不进 =================

    @Test
    void greeting_skipsDecisionLoop() {
        MockHttpServletResponse resp = new MockHttpServletResponse();
        engine.run("在吗？", resp);

        // 一次决策模型都没调：寒暄根本不该进 agent loop，
        // 这是防"模型觉得没干活、反复找工具"最省事的一道防线
        verify(aiClient, never()).chat(anyList(), eq(true));
        verify(aiClient).streamChat(anyList(), any());
        assertTrue(text(resp).contains("event: delta"), "仍要有正文");
    }

    @Test
    void realRequest_entersDecisionLoop() {
        when(aiClient.chat(anyList(), eq(true))).thenReturn(DECISION_REPLY);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        engine.run("帮我把这段话润色一下，总感觉太啰嗦了", resp);

        verify(aiClient, atLeastOnce()).chat(anyList(), eq(true));
    }

    @Test
    void routing_boundaryCases() {
        // 只有「短 + 命中寒暄词」才跳过，其余一律进循环；误判的代价不对称
        assertFalse(MadelineAgentEngine.needsDecisionLoop("你好"));
        assertFalse(MadelineAgentEngine.needsDecisionLoop("你好~"));
        assertFalse(MadelineAgentEngine.needsDecisionLoop("  "));
        assertTrue(MadelineAgentEngine.needsDecisionLoop("帮我润色这段话"));
        assertTrue(MadelineAgentEngine.needsDecisionLoop("你好，帮我看看这段话写得怎么样"));
        assertFalse(MadelineAgentEngine.needsDecisionLoop(null));
    }

    // ================= 空转：同参数重复调工具 =================

    @Test
    void repeatedToolFailure_isStagnant_stopsEarlyAndNotifies() {
        // 工具永远失败 → polishResult 保持 null → 模型会一直重试同一个工具。
        // 这正是原始实现里靠 MAX_STEPS 兜的场景：6 步全耗在同一个失败调用上。
        when(polishTextTool.run(any(), any())).thenReturn(null);
        when(aiClient.chat(anyList(), eq(true))).thenReturn(DECISION_TOOL);

        MockHttpServletResponse resp = new MockHttpServletResponse();
        engine.run("帮我润色一下这段话，拜托了", resp);

        // 关键断言：工具只被真正执行 1 次。第 2 次起被指纹拦下（改为注入提示），
        // 第 3 次判定空转中断——不是靠把 6 步用完。
        verify(polishTextTool, times(1)).run(any(), any());
        // 决策调用 3 次：1 次正常 + 2 次重复（第 2 次提示、第 3 次中断）
        verify(aiClient, times(3)).chat(anyList(), eq(true));

        String body = text(resp);
        assertTrue(body.contains("event: notice"), "降级必须告知用户，不能静默");
        assertTrue(body.contains("卡住了") || body.contains("先按"), "降级文案要可读：" + body);
        assertTrue(body.contains("event: delta"), "刹车之后仍要有一段可用回复");
    }

    @Test
    void toolFailureOnce_thenReply_hasNoDegradeNotice() {
        // 工具失败本身不是刹车：回注失败事实让模型用嘴兜住，属于正常降级路径
        when(polishTextTool.run(any(), any())).thenReturn(null);
        when(aiClient.chat(anyList(), eq(true))).thenReturn(DECISION_TOOL, DECISION_REPLY);

        MockHttpServletResponse resp = new MockHttpServletResponse();
        engine.run("帮我润色一下这段话，拜托了", resp);

        String body = text(resp);
        assertFalse(body.contains("event: notice"), "正常收口不该给用户发降级提示");
        assertTrue(body.contains("event: delta"));
    }

    @Test
    void toolSuccess_thenReply_pushesResultCard() {
        JSONObject out = JSONObject.parseObject(TOOL_OK);
        when(polishTextTool.run(any(), any())).thenReturn(out);
        when(aiClient.chat(anyList(), eq(true))).thenReturn(DECISION_TOOL, DECISION_REPLY);

        MockHttpServletResponse resp = new MockHttpServletResponse();
        engine.run("帮我润色一下这段话，拜托了", resp);

        String body = text(resp);
        assertTrue(body.contains("event: step"), "调工具前应有步骤播报");
        assertTrue(body.contains("event: result"), "润色成功要推对照卡片");
        assertTrue(body.contains("改好了的文本"), "卡片内容应是工具输出");
        verify(polishTextTool, times(1)).run(any(), any());
    }

    // ================= 解析降级 =================

    @Test
    void brokenDecisionJson_fallsBackToReply() {
        // 模型返回非 JSON：不重试、不卡死，直接转 reply 开口
        when(aiClient.chat(anyList(), eq(true))).thenReturn("<<< 我不是 JSON");

        MockHttpServletResponse resp = new MockHttpServletResponse();
        engine.run("帮我把这段话润色一下，总觉得不顺", resp);

        verify(aiClient, times(1)).chat(anyList(), eq(true));
        assertTrue(text(resp).contains("event: delta"));
    }

    @Test
    void chatReturnsNull_fallsBackToReply() {
        // 上游熔断时 chat 直接返回 null：同样只走一步就降级，不空转到步数上限
        when(aiClient.chat(anyList(), eq(true))).thenReturn(null);

        MockHttpServletResponse resp = new MockHttpServletResponse();
        engine.run("帮我把这段话润色一下，总觉得不顺", resp);

        verify(aiClient, times(1)).chat(anyList(), eq(true));
        assertTrue(text(resp).contains("event: delta"));
    }

    // ================= 不变量：任何桩都不能让调用次数失控 =================

    @Test
    void invariant_decisionCallsNeverExceedStepLimit() {
        // 性质断言：不管桩怎么坏，决策调用次数不超过步数上限。
        // 这是"可终止性"作为不变量来测，比逐条校验返回值更能兜住未知的坏法。
        when(polishTextTool.run(any(), any())).thenReturn(null);
        when(aiClient.chat(anyList(), eq(true))).thenAnswer(inv -> {
            // 每次参数都微调：指纹不重复，只有步数上限能兜（震荡型空转）
            return "{\"action\":\"tool\",\"tool\":\"polishText\",\"args\":{\"text\":\""
                    + System.nanoTime() + "这是一段足够长的待润色文字\"}}";
        });

        MockHttpServletResponse resp = new MockHttpServletResponse();
        engine.run("帮我润色一下这段话，拜托了", resp);

        verify(aiClient, atMost(AgentLoopGuard.DEFAULT_MAX_STEPS)).chat(anyList(), eq(true));
        assertTrue(text(resp).contains("event: delta"), "耗尽步数后仍须开口");
    }

    @Test
    void emptyMessage_rejectedBeforeAnyCall() {
        MockHttpServletResponse resp = new MockHttpServletResponse();
        engine.run("   ", resp);

        verifyNoInteractions(aiClient);
        assertEquals(400, resp.getStatus());
        assertTrue(text(resp).contains("消息为空"));
    }

    @Test
    void missingUser_rejectedBeforeAnyCall() {
        UserThreadLocal.remove();
        MockHttpServletResponse resp = new MockHttpServletResponse();
        engine.run("你好", resp);

        verifyNoInteractions(aiClient);
        assertEquals(400, resp.getStatus());
    }
}
