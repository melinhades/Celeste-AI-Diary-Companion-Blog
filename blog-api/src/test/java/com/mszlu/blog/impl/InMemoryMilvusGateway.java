package com.mszlu.blog.impl;

import com.mszlu.blog.service.vector.MilvusGateway;
import com.mszlu.blog.service.vector.MilvusScoredId;
import com.mszlu.blog.service.vector.RetrievalScorer;
import com.mszlu.blog.service.vector.VectorCollection;
import com.mszlu.blog.service.vector.VectorRecord;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 单测用的内存版 Milvus：暴力算余弦模拟 ANN，但**过滤表达式、主键覆盖、删除语义**
 * 与 {@link SdkMilvusGateway} 保持一致。
 * <p>
 * 它验证不了 Milvus 的索引行为（那是集群的事），但能验证真正容易写错的部分：
 * 用户隔离、主键回填、回表补全、融合排序、异常降级。
 */
class InMemoryMilvusGateway implements MilvusGateway {

    private final Map<VectorCollection, Map<String, VectorRecord>> data = new ConcurrentHashMap<>();

    private volatile boolean down;
    private final AtomicInteger searchCalls = new AtomicInteger();

    void setDown(boolean down) {
        this.down = down;
    }

    int searchCalls() {
        return searchCalls.get();
    }

    Map<String, VectorRecord> bucket(VectorCollection collection) {
        return data.computeIfAbsent(collection, key -> new LinkedHashMap<>());
    }

    @Override
    public void ensureCollection(VectorCollection collection, int dimension) {
        bucket(collection);
    }

    @Override
    public void upsert(VectorRecord record) {
        if (down) {
            throw new IllegalStateException("milvus down");
        }
        if (record.getId() == null) {
            throw new IllegalArgumentException("主键为空：索引层要求 MySQL 先回填 id");
        }
        bucket(record.getCollection()).put(record.getId(), record);
    }

    @Override
    public List<MilvusScoredId> search(VectorCollection collection, String userId,
                                       float[] queryVector, int topK) {
        searchCalls.incrementAndGet();
        if (down) {
            throw new IllegalStateException("milvus down");
        }
        List<MilvusScoredId> hits = new ArrayList<>();
        for (VectorRecord record : bucket(collection).values()) {
            if (!sameUser(collection, userId, record.getUserId())) {
                continue;
            }
            double sim = RetrievalScorer.cosine(queryVector, record.getEmbedding());
            hits.add(new MilvusScoredId(record.getId(), sim));
        }
        hits.sort(Comparator.comparingDouble(MilvusScoredId::getSimilarity).reversed());
        return hits.size() > topK ? new ArrayList<>(hits.subList(0, topK)) : hits;
    }

    @Override
    public void delete(VectorCollection collection, String userId, String refId) {
        if (down) {
            throw new IllegalStateException("milvus down");
        }
        Map<String, VectorRecord> bucket = bucket(collection);
        bucket.entrySet().removeIf(entry -> {
            VectorRecord record = entry.getValue();
            if (collection == VectorCollection.MEMORY) {
                boolean userOk = userId == null || userId.equals(record.getUserId());
                boolean refOk = refId == null || refId.equals(record.getId());
                return userOk && refOk;
            }
            boolean userOk = sameUser(collection, userId, record.getUserId());
            boolean refOk = refId == null || refId.equals(record.getRefId());
            return userOk && refOk;
        });
    }

    @Override
    public boolean ping() {
        return !down;
    }

    /** LORE 是公共语料，user_id 落空串，与生产实现一致 */
    private boolean sameUser(VectorCollection collection, String queryUserId, String recordUserId) {
        if (collection == VectorCollection.LORE) {
            return recordUserId == null || recordUserId.isEmpty();
        }
        return queryUserId != null && queryUserId.equals(recordUserId);
    }
}
