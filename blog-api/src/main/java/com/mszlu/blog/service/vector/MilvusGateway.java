package com.mszlu.blog.service.vector;

import java.util.List;

/**
 * Milvus SDK 的极薄封装：只暴露「建集合、写、删、ANN 检索、探活」五件事。
 * <p>
 * 之所以不直接在 {@code MilvusVectorStore} 里调 {@code MilvusServiceClient}，有两个原因：
 * 1. SDK 的 Param/Result 构造繁琐，混在业务逻辑里可读性差；
 * 2. 上层「字段映射、回表补全、融合打分、失败降级」这些真正容易出错的地方，
 *    可以靠一个内存实现（{@code InMemoryMilvusGateway}）在单测里完整跑一遍，
 *    不需要真起 Milvus 集群。
 */
public interface MilvusGateway {

    /**
     * 确保集合存在、索引已建、已 load 到内存。
     * 已就绪时直接返回；dimension 与既有集合不一致时抛异常（换 embedding 模型必须重建集合）。
     */
    void ensureCollection(VectorCollection collection, int dimension);

    /** 写入或覆盖一条向量（主键为 {@link VectorRecord#getId()}） */
    void upsert(VectorRecord record);

    /** 按用户 + 集合做 ANN 检索，返回按相似度倒序的命中 */
    List<MilvusScoredId> search(VectorCollection collection, String userId, float[] queryVector, int topK);

    /**
     * 删除。
     *
     * @param refId 为空表示删该用户在该集合下的全部向量，语义与 {@link VectorStore#delete} 一致
     */
    void delete(VectorCollection collection, String userId, String refId);

    /** 探活：能连通 Milvus 返回 true，任何异常返回 false（不抛） */
    boolean ping();

    /**
     * 删除整个集合。
     * <p>
     * 换 embedding 模型（维度变了）时 Milvus 无法原地改维度，只能 drop 后重建再回填；
     * 集成测试也用它收尾，避免把测试向量留在生产集合里。
     */
    default void dropCollection(VectorCollection collection) {
    }

    /** 释放 gRPC channel；实现无连接时为空实现 */
    default void close() {
    }
}
