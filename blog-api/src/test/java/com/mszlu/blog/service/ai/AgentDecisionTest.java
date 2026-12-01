package com.mszlu.blog.service.ai;

import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 决策协议解析。断言的重点不是「能不能解析出 JSON」，而是
 * <b>各种脏输出会落到哪个分支</b>——因为这个分支决定了她会不会替用户真的动手。
 */
class AgentDecisionTest {

    @Test
    void legacyOutputWithoutVersionIsTreatedAsV1() {
        AgentDecision d = AgentDecision.parse("{\"action\":\"reply\",\"plan\":\"陪她聊聊\",\"mood\":\"默认\"}");

        assertNotNull(d);
        assertEquals(AgentDecision.LEGACY_VERSION, d.version(), "没有 v 的输出必须按老版本解释，不能当成错误");
        assertFalse(d.futureVersion());
        assertEquals("陪她聊聊", d.plan());
    }

    @Test
    void versionParsesFromNumberAndString() {
        assertEquals(2, AgentDecision.parse("{\"v\":2}").version());
        // 模型常把数字写成字符串，两种都必须认
        assertEquals(2, AgentDecision.parse("{\"v\":\"2\"}").version());
    }

    @Test
    void versionAliasIsAccepted() {
        assertEquals(2, AgentDecision.parse("{\"version\":2}").version());
    }

    @Test
    void unparsableVersionFallsBackToLegacy() {
        // 宁可当老版本读（字段集是子集，不会读错），也不要因为版本号写坏就整轮降级
        assertEquals(AgentDecision.LEGACY_VERSION, AgentDecision.parse("{\"v\":\"two\"}").version());
        assertEquals(AgentDecision.LEGACY_VERSION, AgentDecision.parse("{\"v\":{}}").version());
    }

    @Test
    void futureVersionIsFlagged() {
        AgentDecision d = AgentDecision.parse("{\"v\":99,\"action\":\"tool\",\"tool\":\"polishText\"}");
        assertTrue(d.futureVersion());
        assertTrue(d.version() > AgentDecision.CURRENT_VERSION);
    }

    @Test
    void missingActionDefaultsToReply() {
        // 缺 action 时给一个确定的默认值，比让调用方处理 null 安全
        assertEquals(AgentDecision.ACTION_REPLY, AgentDecision.parse("{\"plan\":\"说点什么\"}").action());
        assertEquals(AgentDecision.ACTION_REPLY, AgentDecision.parse("{}").action());
    }

    @Test
    void unknownActionIsDetectable() {
        AgentDecision d = AgentDecision.parse("{\"action\":\"search\",\"plan\":\"x\"}");
        assertTrue(d.unknownAction(), "未实现的动作必须能识别，否则会静默落进 reply 分支");
    }

    @Test
    void toolWithoutNameIsDetectable() {
        AgentDecision d = AgentDecision.parse("{\"action\":\"tool\",\"args\":{}}");
        assertTrue(d.toolWithoutName());
        assertFalse(d.unknownAction(), "action 本身认识，只是缺工具名，两者要分开");
    }

    @Test
    void missingArgsYieldsEmptyObjectNotNull() {
        // 调用方永远不用判 null：这是这次封装最直接的收益
        assertNotNull(AgentDecision.parse("{\"action\":\"tool\",\"tool\":\"polishText\"}").args());
        assertEquals(0, AgentDecision.parse("{\"action\":\"tool\"}").args().size());
    }

    @Test
    void argsAsJsonStringStillReadable() {
        // 上游偶尔把 args 序列化成字符串再塞回来
        AgentDecision d = AgentDecision.parse(
                "{\"action\":\"tool\",\"tool\":\"polishText\",\"args\":\"{\\\"text\\\":\\\"原文\\\"}\"}");
        JSONObject args = d.args();
        assertEquals("原文", args.getString("text"));
    }

    @Test
    void toolCallDetectionIsExplicit() {
        AgentDecision d = AgentDecision.parse("{\"action\":\"tool\",\"tool\":\"polishText\",\"args\":{}}");
        assertTrue(d.isToolCall("polishText"));
        assertFalse(d.isToolCall("otherTool"), "工具名要对得上，不能因为 action=tool 就当成任何工具");
    }

    @Test
    void fencedOutputIsUnwrapped() {
        AgentDecision d = AgentDecision.parse("```json\n{\"action\":\"reply\",\"plan\":\"好\"}\n```");
        assertNotNull(d);
        assertEquals("好", d.plan());
    }

    @Test
    void textAroundJsonIsTolerated() {
        AgentDecision d = AgentDecision.parse("好的，我的决定是：{\"action\":\"reply\",\"plan\":\"嗯\"} 就这样。");
        assertNotNull(d);
        assertEquals("嗯", d.plan());
    }

    @Test
    void garbageReturnsNull() {
        // 解析失败不自己编一个 reply，交给引擎决定怎么降级
        assertNull(AgentDecision.parse(null));
        assertNull(AgentDecision.parse("我觉得还是直接回答比较好"));
        assertNull(AgentDecision.parse("{不是 JSON}"));
    }

    @Test
    void blankFieldsBecomeNull() {
        AgentDecision d = AgentDecision.parse("{\"action\":\"reply\",\"plan\":\"   \",\"mood\":\"\"}");
        assertNull(d.plan(), "只有空白的提纲等于没给，不该让下游拿到一串空格");
        assertNull(d.mood());
    }

    @Test
    void rawIsPreserved() {
        String raw = "{\"action\":\"reply\",\"plan\":\"x\"}";
        assertEquals(raw, AgentDecision.parse(raw).raw());
    }
}
