package com.mszlu.blog.service.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 分块元数据的计算规则。这些断言的作用是把这个类钉死在「可预期的行为」上——
 * 尤其是「指纹算的是送去嵌入的文本，不是正文」这一条，它是向量复用正确性的前提。
 */
class ChunkMetaTest {

    @Test
    void hashIsStableAndWellFormed() {
        String a = ChunkMeta.plain("今天下了很大的雪。", 0).contentHash();
        String b = ChunkMeta.plain("今天下了很大的雪。", 0).contentHash();

        assertEquals(a, b, "同样的输入必须得到同样的指纹，否则每次重存都会全量重算");
        assertEquals(32, a.length(), "MD5 十六进制固定 32 位");
        assertTrue(a.matches("[0-9a-f]{32}"), "必须是小写十六进制，便于直接建索引比较");
    }

    @Test
    void differentContentGetsDifferentHash() {
        String a = ChunkMeta.plain("今天下了很大的雪。", 0).contentHash();
        String b = ChunkMeta.plain("今天下了很大的雨。", 0).contentHash();
        assertNotEquals(a, b);
    }

    @Test
    void seqDoesNotAffectHash() {
        // 段序只用于展示位置，不参与内容判定：同一段文字挪了位置仍然是同一段文字，
        // 没必要因此重算向量
        String a = ChunkMeta.of("内容", "标题：内容", null, 0).contentHash();
        String b = ChunkMeta.of("内容", "标题：内容", null, 5).contentHash();
        assertEquals(a, b);
    }

    @Test
    void titleChangeInvalidatesHash() {
        // 这是刻意的：嵌入输入是「标题：正文」，只改标题时正文没变，
        // 但向量里应该出现新标题的语义。指纹不跟着变就会复用一条「不知道新标题」的旧向量。
        String before = ChunkMeta.of("正文没变", "旧标题：正文没变", null, 0).contentHash();
        String after = ChunkMeta.of("正文没变", "新标题：正文没变", null, 0).contentHash();
        assertNotEquals(before, after, "标题变了必须让指纹失效");
    }

    @Test
    void tokenCountMeasuresBodyNotEmbedText() {
        // token 预算管的是「这段正文塞进 prompt 花多少」，标题前缀只是嵌入时的辅助信号，
        // 不随正文进入召回上下文，所以不能算进 tokenCount
        ChunkMeta meta = ChunkMeta.of("四个汉字", "一个很长很长的标题前缀：四个汉字", null, 0);
        assertEquals(TokenEstimator.of("四个汉字"), meta.tokenCount());
        assertTrue(meta.tokenCount() < TokenEstimator.of(meta.embedText()),
                "正文的 token 必须明显少于带前缀的嵌入文本");
    }

    @Test
    void emptyEmbedTextFallsBackToContent() {
        // 兜底：embedText 传空时指纹算正文，绝不能让所有分片撞成 MD5("") 同一个值——
        // 那会让「内容不同的分片」被判定为可复用，直接把错误的向量写进另一段文字
        ChunkMeta meta = ChunkMeta.of("正文", "", null, 0);
        assertEquals(ChunkMeta.plain("正文", 0).contentHash(), meta.contentHash());
        assertEquals("正文", meta.embedText());
    }

    @Test
    void nullableFieldsStayNull() {
        ChunkMeta meta = ChunkMeta.plain("正文", 3);
        assertNull(meta.headingPath(), "日记没有章节层级，不能编一个假的");
        assertEquals(3, meta.seqInDoc());
    }

    @Test
    void nullContentRejected() {
        assertThrows(IllegalArgumentException.class, () -> ChunkMeta.of(null, "x", null, 0));
    }
}
