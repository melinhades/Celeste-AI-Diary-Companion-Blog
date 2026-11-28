package com.mszlu.blog.service.vector;

import com.mszlu.blog.dao.pojo.DocumentChunk;
import com.mszlu.blog.dao.pojo.Memory;

/**
 * 检索打分的纯函数集合：余弦相似度、时间衰减、重要性融合。
 * <p>
 * 单独抽出来是为了让离线调参工具能用同一套公式跑网格搜索，
 * 避免在测试里复制一份实现导致口径漂移。
 * <p>
 * 另外 {@link #scoreMemory} / {@link #scoreDiary} 把「各集合的融合策略」也收敛到这里：
 * MySQL 全量实现与 Milvus ANN 实现必须给出同一个分数，否则换存储会悄悄改变召回排序。
 */
public final class RetrievalScorer {

    private RetrievalScorer() {
    }

    /** 余弦相似度；维度不一致或零向量返回 0 */
    public static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) {
            return 0;
        }
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        if (na == 0 || nb == 0) {
            return 0;
        }
        return dot / (Math.sqrt(na) * Math.sqrt(nb));
    }

    /**
     * 时间衰减：exp(-Δt / τ)，τ 以天计；返回 (0, 1]。
     * 时间戳为空、未来时间或 τ 非法时按「不过期」处理。
     */
    public static double timeDecay(Long timestampMs, int tauDays, long nowMs) {
        if (timestampMs == null) {
            return 1.0;
        }
        double deltaSec = (nowMs - timestampMs) / 1000.0;
        if (deltaSec <= 0) {
            return 1.0;
        }
        double tauSec = tauDays * 86400.0;
        if (tauSec <= 0) {
            return 1.0;
        }
        return Math.exp(-deltaSec / tauSec);
    }

    /**
     * 重要性融合：floor + (1-floor)·importance/10，importance 收敛到 1-10。
     * floor=1 表示完全不考虑重要性；null 兜底 1.0。
     */
    public static double importanceWeight(Integer importance, double floor) {
        if (importance == null) {
            return 1.0;
        }
        double f = Math.max(0.0, Math.min(1.0, floor));
        int imp = Math.max(1, Math.min(10, importance));
        return f + (1.0 - f) * (imp / 10.0);
    }

    /**
     * 记忆的融合分：相似度 × 时间衰减（优先用 lastMentionedTime）× 重要性权重。
     * <p>
     * 是 MySQL 实现与 Milvus 实现唯一认可的算法，改公式只改这里。
     */
    public static double scoreMemory(Memory memory, double similarity,
                                     int tauDays, double importanceFloor, long nowMs) {
        Long tRef = memory.getLastMentionedTime() != null
                ? memory.getLastMentionedTime() : memory.getCreateDate();
        return similarity
                * timeDecay(tRef, tauDays, nowMs)
                * importanceWeight(memory.getImportance(), importanceFloor);
    }

    /**
     * 日记分片的融合分：相似度 × 时间衰减。
     * 公共设定（lore）不走这里，它直接用相似度、不随时间衰减。
     */
    public static double scoreDiary(DocumentChunk chunk, double similarity, int tauDays, long nowMs) {
        return similarity * timeDecay(chunk.getCreateDate(), tauDays, nowMs);
    }
}
