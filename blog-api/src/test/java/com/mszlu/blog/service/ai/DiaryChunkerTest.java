package com.mszlu.blog.service.ai;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 日记切分。重点不在「切得漂不漂亮」，而在两件会真正丢内容的事：
 * 上限截断是否可控，以及正常范围内的切分是否把句子丢了。
 */
class DiaryChunkerTest {

    /** 造一段 n 句、每句约 30 字的正文 */
    private static String body(int sentences) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sentences; i++) {
            sb.append("这是第").append(i).append("句话用来把正文撑长一些好让它被切成很多片。");
        }
        return sb.toString();
    }

    @Test
    void blankInputYieldsNoChunk() {
        assertTrue(DiaryChunker.chunk(null, 10).isEmpty());
        assertTrue(DiaryChunker.chunk("   ", 10).isEmpty());
    }

    @Test
    void shortTextIsSingleChunk() {
        List<String> chunks = DiaryChunker.chunk("今天下了很大的雪。我很开心。", 10);
        assertEquals(1, chunks.size());
        assertEquals("今天下了很大的雪。我很开心。", chunks.get(0));
    }

    @Test
    void eachChunkStaysWithinLimit() {
        List<String> chunks = DiaryChunker.chunk(body(20), 100);
        assertTrue(chunks.size() > 1, "20 句 × 30 字必须被切成多片");
        for (String c : chunks) {
            assertTrue(c.length() <= DiaryChunker.CHUNK_MAX,
                    "单片超长会稀释向量语义：" + c.length() + " > " + DiaryChunker.CHUNK_MAX);
        }
    }

    @Test
    void noSentenceIsLostWhenUnderCap() {
        // 上限足够大时，所有句子都应该出现在某一片里（顺序也保持）
        String text = body(5);
        List<String> chunks = DiaryChunker.chunk(text, 100);

        String joined = String.join("", chunks);
        assertEquals(text, joined, "上限没触发时，拼起来必须还是原文");
    }

    @Test
    void capTruncatesButKeepsPrefix() {
        // 这是关键行为：超过上限是有损的（成本决定），但保留的必须是开头而不是尾部，
        // 且片数严格等于上限——旧实现是攒够 8 片就 return，看起来一样，
        // 区别在于现在会打 WARN 告诉运维丢了多少字
        List<String> chunks = DiaryChunker.chunk(body(60), 5);

        assertEquals(5, chunks.size());
        String joined = String.join("", chunks);
        assertTrue(body(60).startsWith(joined), "保留的应该是前若干片，顺序不能乱");
        assertTrue(joined.length() < body(60).length(), "确实丢了内容，这是设计的取舍");
    }

    @Test
    void nonPositiveCapTreatedAsOne() {
        assertEquals(1, DiaryChunker.chunk(body(10), 0).size());
        assertEquals(1, DiaryChunker.chunk(body(10), -3).size());
    }

    @Test
    void cutsAtChineseAndAsciiPunctuation() {
        List<String> chunks = DiaryChunker.chunk("第一句。第二句！第三句？fourth line\nfifth", 100);
        // 没到 110 字，整段应留在一片里，且不丢任何片段
        assertEquals(1, chunks.size());
        assertTrue(chunks.get(0).contains("fourth line"));
    }
}
