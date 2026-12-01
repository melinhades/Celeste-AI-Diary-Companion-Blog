package com.mszlu.blog.service.ai;

import com.mszlu.blog.dao.pojo.DocumentChunk;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 决定「重新保存一篇文档时，哪些分片可以复用旧向量」。
 *
 * <p>抽成纯函数是为了能断言成本：给定「新分片 + 旧分片」，直接数出这次要调几次嵌入接口。
 * 如果这段逻辑长在 {@code chunkDiary} 里（依赖 AiClient、VectorStore、线程池、锁），
 * 就只能靠人工盯着日志猜「到底省没省」。
 *
 * <p>三条不可复用的判定，每一条都对应一种真实情况：
 *
 * <ul>
 *   <li>旧分片没有 hash —— 迁移前写入的历史数据，无法证明内容相同；</li>
 *   <li>旧分片 embedding 为空 —— 之前嵌入失败或还在异步补算，复用它等于写入一条空向量；</li>
 *   <li>hash 对不上 —— 内容或标题变了。</li>
 * </ul>
 */
public final class ChunkReusePlanner {

    private ChunkReusePlanner() {
    }

    /** 单个分片的处置结果：要么复用一份旧向量，要么标记为需要重新嵌入 */
    public static final class Step {

        private final ChunkMeta meta;

        private final String reusableEmbedding;

        private Step(ChunkMeta meta, String reusableEmbedding) {
            this.meta = meta;
            this.reusableEmbedding = reusableEmbedding;
        }

        public ChunkMeta meta() {
            return meta;
        }

        public boolean reusable() {
            return reusableEmbedding != null;
        }

        /** 可复用时的旧向量 JSON；需要重新嵌入时为 null */
        public String reusableEmbedding() {
            return reusableEmbedding;
        }
    }

    public static final class Plan {

        private final List<Step> steps;

        private Plan(List<Step> steps) {
            this.steps = Collections.unmodifiableList(steps);
        }

        public List<Step> steps() {
            return steps;
        }

        /** 需要真正调嵌入接口的分片（保持原有顺序） */
        public List<ChunkMeta> needEmbed() {
            List<ChunkMeta> out = new ArrayList<>();
            for (Step s : steps) {
                if (!s.reusable()) {
                    out.add(s.meta());
                }
            }
            return out;
        }

        public int reuseCount() {
            return steps.size() - needEmbed().size();
        }

        public int embedCount() {
            return needEmbed().size();
        }
    }

    /**
     * @param incoming 本次切分出的分片（顺序即段序）
     * @param existing 这批文档当前已存的分片，可为 null
     */
    public static Plan plan(List<ChunkMeta> incoming, List<DocumentChunk> existing) {
        if (incoming == null || incoming.isEmpty()) {
            return new Plan(new ArrayList<>());
        }
        Map<String, String> byHash = new HashMap<>();
        if (existing != null) {
            for (DocumentChunk old : existing) {
                String hash = old.getContentHash();
                String emb = old.getEmbedding();
                // 没有指纹或没有向量都不可复用；putIfAbsent 保证同一 hash 只认第一条
                if (hash == null || hash.isEmpty() || emb == null || emb.isEmpty()) {
                    continue;
                }
                byHash.putIfAbsent(hash, emb);
            }
        }
        List<Step> steps = new ArrayList<>(incoming.size());
        for (ChunkMeta meta : incoming) {
            steps.add(new Step(meta, byHash.get(meta.contentHash())));
        }
        return new Plan(steps);
    }
}
