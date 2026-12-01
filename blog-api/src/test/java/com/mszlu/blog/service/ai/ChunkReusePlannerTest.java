package com.mszlu.blog.service.ai;

import com.mszlu.blog.dao.pojo.DocumentChunk;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 向量复用计划。这里的每一条断言都对应一次「要不要为这次保存付嵌入费」的判定，
 * 所以除了断言复用数量，也断言了「复用拿到的确实是那条旧向量」。
 */
class ChunkReusePlannerTest {

    /** 计划器只认指纹和向量，正文不参与判定，所以这里不设 content */
    private static DocumentChunk old(String hash, String embedding) {
        DocumentChunk c = new DocumentChunk();
        c.setContentHash(hash);
        c.setEmbedding(embedding);
        return c;
    }

    private static ChunkMeta meta(String content, String title, int seq) {
        return ChunkMeta.of(content, title + "：" + content, null, seq);
    }

    @Test
    void unchangedDocumentReusesEverything() {
        List<ChunkMeta> incoming = List.of(meta("第一段", "标题", 0), meta("第二段", "标题", 1));
        List<DocumentChunk> existing = new ArrayList<>();
        for (ChunkMeta m : incoming) {
            existing.add(old(m.contentHash(), "[0.1,0.2]"));
        }

        ChunkReusePlanner.Plan plan = ChunkReusePlanner.plan(incoming, existing);

        assertEquals(2, plan.reuseCount());
        assertEquals(0, plan.embedCount(), "一个字都没改却要重算向量，就是这次改动要解决的问题");
        assertEquals("[0.1,0.2]", plan.steps().get(0).reusableEmbedding());
    }

    @Test
    void singleEditedChunkOnlyReembedsThatChunk() {
        List<ChunkMeta> incoming = List.of(meta("第一段", "标题", 0), meta("第二段改了", "标题", 1),
                meta("第三段", "标题", 2));
        List<DocumentChunk> existing = List.of(
                old(meta("第一段", "标题", 0).contentHash(), "[1]"),
                old(meta("第二段", "标题", 1).contentHash(), "[2]"),
                old(meta("第三段", "标题", 2).contentHash(), "[3]"));

        ChunkReusePlanner.Plan plan = ChunkReusePlanner.plan(incoming, existing);

        assertEquals(2, plan.reuseCount());
        assertEquals(1, plan.embedCount());
        assertEquals("第二段改了", plan.needEmbed().get(0).content(),
                "只有改动的那片该重新嵌入");
    }

    @Test
    void titleChangeReembedsEverything() {
        // 用户只改了日记标题。正文一个字没动，但嵌入输入变了（「新标题：正文」），
        // 复用旧向量会让检索时「标题关键词」命中而向量里没有它的语义
        List<ChunkMeta> incoming = List.of(meta("正文", "新标题", 0));
        List<DocumentChunk> existing = List.of(
                old(meta("正文", "旧标题", 0).contentHash(), "[9]"));

        ChunkReusePlanner.Plan plan = ChunkReusePlanner.plan(incoming, existing);

        assertEquals(0, plan.reuseCount());
        assertEquals(1, plan.embedCount());
    }

    @Test
    void appendedChunkOnlyReembedsNewPart() {
        List<ChunkMeta> incoming = List.of(meta("原有内容", "标题", 0), meta("今天补写的一段", "标题", 1));
        List<DocumentChunk> existing = List.of(
                old(meta("原有内容", "标题", 0).contentHash(), "[7]"));

        ChunkReusePlanner.Plan plan = ChunkReusePlanner.plan(incoming, existing);

        assertEquals(1, plan.reuseCount());
        assertEquals(1, plan.embedCount());
        assertEquals("今天补写的一段", plan.needEmbed().get(0).content());
    }

    @Test
    void legacyChunkWithoutHashIsNeverReused() {
        // 迁移前的历史分片没有指纹。不能说「content 看起来一样」就复用——
        // 没有指纹就没有证据，宁可多算一次
        List<ChunkMeta> incoming = List.of(meta("正文", "标题", 0));
        List<DocumentChunk> existing = List.of(old(null, "[5]"));

        ChunkReusePlanner.Plan plan = ChunkReusePlanner.plan(incoming, existing);

        assertEquals(0, plan.reuseCount());
        assertEquals(1, plan.embedCount());
    }

    @Test
    void blankEmbeddingIsNotReusable() {
        // 上次嵌入失败留下的空向量：复用它等于把「检索不到」永久固化下来
        List<ChunkMeta> incoming = List.of(meta("正文", "标题", 0));
        String hash = meta("正文", "标题", 0).contentHash();
        List<DocumentChunk> existing = List.of(old(hash, ""),
                old(hash, null));

        ChunkReusePlanner.Plan plan = ChunkReusePlanner.plan(incoming, existing);

        assertEquals(0, plan.reuseCount());
        assertFalse(plan.steps().get(0).reusable());
    }

    @Test
    void duplicateHashTakesFirstEmbedding() {
        // 同一篇里两段文字完全一样（重复写的一句话）只存一条向量就够了，
        // 但必须是确定的那一条，不能随机
        List<ChunkMeta> incoming = List.of(meta("重复的一句", "标题", 0), meta("重复的一句", "标题", 1));
        String hash = meta("重复的一句", "标题", 0).contentHash();
        List<DocumentChunk> existing = List.of(
                old(hash, "[first]"),
                old(hash, "[second]"));

        ChunkReusePlanner.Plan plan = ChunkReusePlanner.plan(incoming, existing);

        assertEquals(2, plan.reuseCount());
        assertEquals("[first]", plan.steps().get(0).reusableEmbedding());
        assertEquals("[first]", plan.steps().get(1).reusableEmbedding());
    }

    @Test
    void emptyInputProducesEmptyPlan() {
        assertTrue(ChunkReusePlanner.plan(List.of(), List.of()).steps().isEmpty());
        assertTrue(ChunkReusePlanner.plan(null, null).steps().isEmpty());
    }

    @Test
    void nullExistingListIsTreatedAsFirstSave() {
        ChunkReusePlanner.Plan plan = ChunkReusePlanner.plan(List.of(meta("正文", "标题", 0)), null);
        assertEquals(1, plan.embedCount());
    }
}
