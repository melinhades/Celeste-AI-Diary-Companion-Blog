package com.mszlu.blog.impl;

import com.mszlu.blog.dao.pojo.Persona;
import com.mszlu.blog.service.ai.PromptBuilder;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 中性话不该被演成紧张。
 *
 * <p>之前两份人设（默认角色卡 + madelineCore）都把焦虑写成说话常态，三段对话示例
 * 又全是沉重话题，结果「你好」稳定回「嗨。玛德琳又有点紧张了。」、情绪一律「不安」。
 * 这里钉住「焦虑是背景、不是语气」这条约束，防止以后改文案又改回去。
 */
class PersonaToneGuardTest {

    private static Persona madeline() {
        Persona p = new Persona();
        p.setName("Madeline");
        p.setCharacterCard(PersonaServiceImpl.DEFAULT_CHARACTER_CARD);
        return p;
    }

    @Test
    void defaultCardTreatsAnxietyAsBackground() {
        String card = PersonaServiceImpl.DEFAULT_CHARACTER_CARD;
        assertTrue(card.contains("这段经历是背景，不是你说话的语气"));
        assertTrue(card.contains("不提自己的紧张"));
        assertFalse(card.contains("胸口常常发紧，脑子停不下来"));
    }

    @Test
    void coreBansThirdPersonSelfNarrationAndForcesNeutralEmotion() {
        String prompt = PromptBuilder.chatSystem(madeline(), List.of());
        assertTrue(prompt.contains("背景设定，不是说话语气"));
        assertTrue(prompt.contains("禁止写成「玛德琳又有点紧张了」"));
        assertTrue(prompt.contains("一律「默认」"));
    }

    @Test
    void examplesIncludeALightweightNeutralReply() {
        String prompt = PromptBuilder.chatSystem(madeline(), List.of());
        assertTrue(prompt.contains("用户：「今天午饭吃了啥？」"));
        assertTrue(prompt.contains("你：「随便对付了一口"));
    }

    @Test
    void compactPromptKeepsTheSameGuard() {
        String compact = PromptBuilder.chatSystemCompact(madeline(), List.of());
        assertTrue(compact.contains("别写成「玛德琳又有点紧张了」"));
        assertTrue(compact.contains("一律「默认」"));
    }
}
