package com.mszlu.blog.service.vector;

/**
 * Milvus ANN 检索的单条命中：只有主键与相似度。
 * <p>
 * 完整业务字段由调用方回 MySQL 补全（见 {@code MilvusVectorStore}），
 * 因此这里刻意不携带 Memory / DocumentChunk，避免把「索引层」和「权威存储」耦在一起。
 */
public class MilvusScoredId {

    private final String id;
    private final double similarity;

    public MilvusScoredId(String id, double similarity) {
        this.id = id;
        this.similarity = similarity;
    }

    public String getId() {
        return id;
    }

    public double getSimilarity() {
        return similarity;
    }
}
