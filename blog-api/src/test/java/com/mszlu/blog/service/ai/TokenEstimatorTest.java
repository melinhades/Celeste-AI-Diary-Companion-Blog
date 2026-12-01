package com.mszlu.blog.service.ai;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TokenEstimator} 的档位测试，外加一条"只有一套估算"的守卫。
 */
class TokenEstimatorTest {

    @Test
    void cjkOneCharOneToken() {
        assertEquals(1, TokenEstimator.of("玛"));
        assertEquals(6, TokenEstimator.of("帮我把这段话"));
        assertEquals(0, TokenEstimator.of(""));
        assertEquals(0, TokenEstimator.of(null));
    }

    @Test
    void asciiFourCharsOneToken_roundsUp() {
        assertEquals(1, TokenEstimator.of("abcd"));
        assertEquals(2, TokenEstimator.of("abcde"), "3 个字符也要算 1 token，宁可高估");
        assertEquals(100, TokenEstimator.of("a".repeat(400)));
    }

    @Test
    void mixedText_countsBothHalves() {
        // 4 个英文（1）+ 2 个中文（2）
        assertEquals(3, TokenEstimator.of("abcd中文"));
    }

    @Test
    void fullWidthPunctuationCountsAsCjk() {
        // 全角标点在真实 tokenizer 里和汉字一样贵，不能按 ASCII 折算
        assertEquals(3, TokenEstimator.of("你好，"));
    }

    @Test
    void ofAll_sumsRoleAndContent_andSkipsNull() {
        List<AiMessage> messages = new ArrayList<>();
        messages.add(new AiMessage("user", "你好"));
        messages.add(null);
        messages.add(new AiMessage("assistant", "在"));
        // user=1 + 你好=2 + assistant=3 + 在=1
        assertEquals(7, TokenEstimator.ofAll(messages));
        assertEquals(0, TokenEstimator.ofAll(null));
        assertEquals(0, TokenEstimator.ofAll(new ArrayList<>()));
    }

    /**
     * 这条是"统一账本"的验收断言：三处调用点必须给出同一个数。
     * 改动前 AgentLoopGuard 和 PromptEvalRecorder 对同一段中文差 1.5 倍，
     * 于是"预算还剩多少"和"这一轮花了多少"永远对不上账。
     */
    @Test
    void allCallSitesAgree() {
        String sample = "帮我把这段润色一下 and rewrite this paragraph in 40 words";
        int canonical = TokenEstimator.of(sample);
        assertEquals(canonical, AgentLoopGuard.estimateTokens(sample),
                "AgentLoopGuard 必须委托 TokenEstimator");
        assertEquals(canonical, PromptEvalRecorder.estimateTokens(sample),
                "PromptEvalRecorder 必须委托 TokenEstimator");
        assertTrue(canonical > 0);
    }
}
