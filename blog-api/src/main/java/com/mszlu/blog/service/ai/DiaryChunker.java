package com.mszlu.blog.service.ai;

import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 日记正文切分：按句号级标点切句，贪心攒成不超过 {@link #CHUNK_MAX} 字的片。
 *
 * <p>从 {@code MemoryServiceImpl} 里抽出来只为一个理由：<b>上限行为要能被断言</b>。
 * 原来它在 Service 的私有方法里，要验证「超长日记的后半段是不是被静默丢了」，
 * 只能起 Spring 上下文、造一篇长日记、盯着日志猜。
 *
 * <p>两个刻意的决定：
 *
 * <ul>
 *   <li><b>不做片间 overlap。</b> 重叠句能让跨片语义连贯，但会让同一句同时出现在
 *       两片召回结果里，用户看到重复的「她记得的事」。宁可断开也不要重复。</li>
 *   <li><b>超上限仍有损，但有日志。</b> 单篇最多 {@code maxChunks} 片，超出部分不进知识库——
 *       这是成本决定，不是 bug。但它必须留下可观测的痕迹，
 *       所以这里打 WARN 带上被丢弃的字数，让人能据此调配置。</li>
 * </ul>
 */
@Slf4j
public final class DiaryChunker {

    /** 单片目标字数上限 */
    public static final int CHUNK_MAX = 110;

    private static final Pattern SENTENCE = Pattern.compile("[^。！？!?\\n]+[。！？!?\\n]?");

    private DiaryChunker() {
    }

    /**
     * @param text      日记正文
     * @param maxChunks 单篇最多几片；&le;0 视作 1
     */
    public static List<String> chunk(String text, int maxChunks) {
        if (text == null || text.isBlank()) {
            return new ArrayList<>();
        }
        List<String> sentences = new ArrayList<>();
        Matcher m = SENTENCE.matcher(text);
        while (m.find()) {
            String s = m.group().trim();
            if (!s.isEmpty()) {
                sentences.add(s);
            }
        }

        List<String> chunks = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String s : sentences) {
            if (cur.length() > 0 && cur.length() + s.length() > CHUNK_MAX) {
                chunks.add(cur.toString());
                cur = new StringBuilder(s);
            } else {
                cur.append(s);
            }
        }
        if (cur.length() > 0) {
            chunks.add(cur.toString());
        }

        int limit = Math.max(1, maxChunks);
        if (chunks.size() > limit) {
            int droppedChars = 0;
            for (int i = limit; i < chunks.size(); i++) {
                droppedChars += chunks.get(i).length();
            }
            log.warn("日记分片超出单篇上限，丢弃 {} 字（{} 片 / 上限 {} 片），"
                    + "调大 rag.chunk.max-per-diary 可保住", droppedChars, chunks.size(), limit);
            return new ArrayList<>(chunks.subList(0, limit));
        }
        return chunks;
    }
}
