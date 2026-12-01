package com.mszlu.blog.service.ai;

import com.mszlu.blog.vo.ContextChunk;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 参考资料块的拼装。改这里之前只有「来源 + 正文」，
 * 模型知道「这是她日记里的一句」，但不知道是哪篇、第几段、属于设定文档的哪一节。
 */
class PromptBuilderContextBlockTest {

    @Test
    void diaryChunkCarriesPosition() {
        String block = PromptBuilder.contextBlock(List.of(
                new ContextChunk("diary", "今天雪很大。", "《雪》第2段里写过", 0.8, 6)));

        assertTrue(block.contains("[她的日记] 《雪》第2段里写过：今天雪很大。"),
                "位置必须拼在正文前，模型才能说「你写《雪》的时候提过」：" + block);
    }

    @Test
    void loreChunkCarriesSection() {
        String block = PromptBuilder.contextBlock(List.of(
                new ContextChunk("lore", "Oshiro 是酒店的管理员。", "章节「Plot」", 0.7, 10)));

        assertTrue(block.contains("[Celeste设定] 章节「Plot」：Oshiro 是酒店的管理员。"), block);
        // 来源名已在方括号里，位置文案不该再重复一次「Celeste设定」
        assertFalse(block.contains("Celeste设定·Celeste设定"), block);
    }

    @Test
    void missingLabelDoesNotProduceDanglingColon() {
        // 历史记忆没有可靠位置时 label 为 null。此时不能输出「[她的日记] ：正文」这种残句
        String block = PromptBuilder.contextBlock(List.of(
                new ContextChunk("diary", "记不清是哪天了。", null, 0.5, 8)));

        assertTrue(block.contains("[她的日记] 记不清是哪天了。"), block);
        assertFalse(block.contains("] ："), "没有位置就不要留一个悬空冒号：" + block);
    }

    @Test
    void blankLabelTreatedAsAbsent() {
        String block = PromptBuilder.contextBlock(List.of(
                new ContextChunk("memory", "她怕打雷。", "  ", 0.6, 5)));
        assertFalse(block.contains("]  ："), block);
        assertTrue(block.contains("她怕打雷。"), block);
    }
}
