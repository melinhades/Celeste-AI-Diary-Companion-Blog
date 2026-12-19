package com.mszlu.blog.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mszlu.blog.dao.mapper.DocumentChunkMapper;
import com.mszlu.blog.dao.mapper.MemoryMapper;
import com.mszlu.blog.dao.pojo.DocumentChunk;
import com.mszlu.blog.dao.pojo.Memory;
import com.mszlu.blog.service.vector.RetrievalScorer;
import com.mszlu.blog.service.vector.VectorCollection;
import com.mszlu.blog.service.vector.VectorHit;
import com.mszlu.blog.service.vector.VectorQuery;
import com.mszlu.blog.service.vector.VectorRecord;
import com.mszlu.blog.service.vector.VectorStore;
import com.mszlu.blog.service.vector.MilvusGateway;
import com.mszlu.blog.service.vector.MilvusScoredId;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 向量存储的 Milvus 实现：两段式检索。
 * <p>
 * 第一段 ANN 召回——Milvus 按 user_id 过滤做 HNSW 近邻检索，只带回「主键 + 相似度」；
 * 第二段回表精排——按主键批量回 MySQL 取回 Memory / DocumentChunk 全字段，再用
 * {@link RetrievalScorer} 算时间衰减、重要性融合，过滤阈值、排序、截断 topN。
 * <p>
 * 为什么不让 Milvus 直接给最终结果：时间衰减依赖 lastMentionedTime（每次被拼进 prompt 都会变），
 * 重要性也允许业务侧改，把这些易变字段同步进向量库代价高于回表一次批量查询；而 MySQL 才是权威存储，
 * 回表天然避免「向量库与业务库不一致」导致的脏召回。
 * <p>
 * 降级：Milvus 任何异常都只在 {@link #DEGRADE_COOLDOWN_MS} 内切到 {@link MysqlVectorStore} 全量实现，
 * 冷却结束自动半开重试。写路径始终先落 MySQL，Milvus 写失败只告警不抛——索引坏了不能影响"记住这件事"。
 */
@Slf4j
public class MilvusVectorStore implements VectorStore {

    /** 熔断冷却：Milvus 出错后这段时间内直接走 MySQL，到点后放一个请求去试探 */
    private static final long DEGRADE_COOLDOWN_MS = 60_000L;

    private final MysqlVectorStore relational;
    private final MemoryMapper memoryMapper;
    private final DocumentChunkMapper chunkMapper;
    private final MilvusGateway gateway;

    private final double similarityThreshold;
    private final int decayTauDays;
    private final double importanceFloor;
    private final int memoryRecallLimit;
    private final int diaryRecallLimit;
    private final int loreRecallLimit;

    /** 降级截止时间戳；0 表示健康 */
    private volatile long degradedUntil;

    public MilvusVectorStore(MysqlVectorStore relational, MemoryMapper memoryMapper,
                             DocumentChunkMapper chunkMapper, MilvusGateway gateway,
                             double similarityThreshold, int decayTauDays, double importanceFloor,
                             int memoryRecallLimit, int diaryRecallLimit, int loreRecallLimit) {
        this.relational = relational;
        this.memoryMapper = memoryMapper;
        this.chunkMapper = chunkMapper;
        this.gateway = gateway;
        this.similarityThreshold = similarityThreshold;
        this.decayTauDays = decayTauDays;
        this.importanceFloor = importanceFloor;
        this.memoryRecallLimit = memoryRecallLimit;
        this.diaryRecallLimit = diaryRecallLimit;
        this.loreRecallLimit = loreRecallLimit;
    }

    @Override
    public List<VectorHit> search(VectorQuery query) {
        if (query == null || query.getQueryVector() == null) {
            return new ArrayList<>();
        }
        if (isDegraded()) {
            return relational.search(query);
        }
        try {
            int topK = recallLimit(query.getCollection());
            List<MilvusScoredId> recalled = gateway.search(
                    query.getCollection(), query.getUserId(), query.getQueryVector(), topK);
            if (recalled.isEmpty()) {
                // 索引还没回填（例如刚切到 Milvus、历史向量只在 MySQL），回落权威存储避免召回骤降为空
                return relational.search(query);
            }
            List<VectorHit> hits = rescore(query, recalled);
            hits.sort(Comparator.comparingDouble(VectorHit::getScore).reversed());
            if (query.getLimit() > 0 && hits.size() > query.getLimit()) {
                return new ArrayList<>(hits.subList(0, query.getLimit()));
            }
            return hits;
        } catch (Exception e) {
            markDegraded(e);
            return relational.search(query);
        }
    }

    /** 第二段：按 ANN 返回的主键批量回表，补齐业务字段后按统一公式精排 */
    private List<VectorHit> rescore(VectorQuery query, List<MilvusScoredId> recalled) {
        // 同一主键只保留最高相似度，并记住顺序以便按相似度倒序构造
        Map<String, Double> simById = new LinkedHashMap<>();
        for (MilvusScoredId hit : recalled) {
            simById.putIfAbsent(hit.getId(), hit.getSimilarity());
        }
        List<String> ids = new ArrayList<>(simById.keySet());
        long nowMs = System.currentTimeMillis();
        List<VectorHit> hits = new ArrayList<>();

        if (query.getCollection() == VectorCollection.MEMORY) {
            Map<String, Memory> byId = new HashMap<>();
            for (Memory memory : memoryMapper.selectBatchIds(ids)) {
                byId.put(memory.getId(), memory);
            }
            for (String id : ids) {
                Memory memory = byId.get(id);
                if (memory == null) {
                    continue;  // 向量库残留：MySQL 已删除
                }
                double sim = simById.get(id);
                if (sim <= similarityThreshold) {
                    continue;
                }
                hits.add(VectorHit.ofMemory(memory, sim,
                        RetrievalScorer.scoreMemory(memory, sim, decayTauDays, importanceFloor, nowMs)));
            }
            return hits;
        }

        Map<String, DocumentChunk> byId = new HashMap<>();
        for (DocumentChunk chunk : chunkMapper.selectBatchIds(ids)) {
            byId.put(chunk.getId(), chunk);
        }
        for (String id : ids) {
            DocumentChunk chunk = byId.get(id);
            if (chunk == null) {
                continue;
            }
            double sim = simById.get(id);
            if (sim <= similarityThreshold) {
                continue;
            }
            double score = query.getCollection() == VectorCollection.LORE
                    ? sim  // 公共设定不过时，直接用相似度
                    : RetrievalScorer.scoreDiary(chunk, sim, decayTauDays, nowMs);
            hits.add(VectorHit.ofChunk(chunk, sim, score));
        }
        return hits;
    }

    @Override
    public void upsert(VectorRecord record) {
        if (record == null || record.getEmbedding() == null) {
            return;
        }
        // 权威存储先落，MySQL 写成功后 record.id 才被回填（分片主键由 MyBatis-Plus 生成）
        relational.upsert(record);
        if (record.getId() == null) {
            return;
        }
        try {
            gateway.upsert(record);
        } catch (Exception e) {
            // 索引写失败不影响业务：下次回填或重建索引会补齐
            log.warn("Milvus 写入失败，已跳过索引: collection={} id={} cause={}",
                    record.getCollection(), record.getId(), e.getMessage());
        }
    }

    @Override
    public void delete(VectorCollection collection, String userId, String refId) {
        relational.delete(collection, userId, refId);
        try {
            gateway.delete(collection, userId, refId);
        } catch (Exception e) {
            log.warn("Milvus 删除失败，索引将残留: collection={} userId={} refId={} cause={}",
                    collection, userId, refId, e.getMessage());
        }
    }

    @Override
    public void purgeDiary(String userId, String diaryId) {
        relational.invalidate(userId);
        try {
            gateway.delete(VectorCollection.DIARY, userId, diaryId);
        } catch (Exception e) {
            throw new IllegalStateException("日记索引清理失败", e);
        }
    }

    @Override
    public void invalidate(String userId) {
        relational.invalidate(userId);
    }

    /**
     * 单条失效同样透给 MySQL 实现：召回抽稀时仍会回表补全内容，
     * 那条路径用的是关系库的向量缓存，不是 Milvus 的索引。
     */
    @Override
    public void invalidate(String userId, String recordId) {
        relational.invalidate(userId, recordId);
    }

    @Override
    public boolean healthy() {
        if (!isDegraded()) {
            try {
                if (gateway.ping()) {
                    return true;
                }
            } catch (Exception e) {
                log.warn("Milvus 健康检查异常: {}", e.getMessage());
            }
        }
        return relational.healthy();
    }

    /**
     * 全量回填：把 MySQL 里已有的 embedding 灌进 Milvus。
     * <p>
     * 从 MySQL 切换到 Milvus 时，历史向量只存在于 TEXT 列里，不回填就会"新记忆能搜到、老记忆搜不到"。
     * 幂等：主键固定，重复执行只是覆盖同一批记录。
     *
     * @return 成功写入的向量条数
     */
    public int backfillAll() {
        int count = 0;
        LambdaQueryWrapper<Memory> memoryWrapper = new LambdaQueryWrapper<>();
        memoryWrapper.isNotNull(Memory::getEmbedding);
        for (Memory memory : memoryMapper.selectList(memoryWrapper)) {
            float[] vec = MysqlVectorStore.parseVec(memory.getEmbedding());
            if (vec == null) {
                continue;
            }
            if (writeQuietly(VectorRecord.forMemory(memory.getId(), memory.getUserId(), vec))) {
                count++;
            }
        }

        LambdaQueryWrapper<DocumentChunk> chunkWrapper = new LambdaQueryWrapper<>();
        chunkWrapper.isNotNull(DocumentChunk::getEmbedding);
        for (DocumentChunk chunk : chunkMapper.selectList(chunkWrapper)) {
            float[] vec = MysqlVectorStore.parseVec(chunk.getEmbedding());
            if (vec == null) {
                continue;
            }
            VectorCollection collection = chunk.getUserId() == null
                    ? VectorCollection.LORE : VectorCollection.DIARY;
            VectorRecord record = VectorRecord.forChunk(collection, chunk.getUserId(), chunk.getSource(),
                    chunk.getRefId(), chunk.getTitle(), chunk.getContent(), chunk.getCreateDate(), vec);
            record.setId(chunk.getId());
            if (writeQuietly(record)) {
                count++;
            }
        }
        log.info("Milvus 索引回填完成，写入 {} 条向量", count);
        return count;
    }

    private boolean writeQuietly(VectorRecord record) {
        try {
            gateway.upsert(record);
            return true;
        } catch (Exception e) {
            log.warn("Milvus 回填失败: id={} cause={}", record.getId(), e.getMessage());
            return false;
        }
    }

    private int recallLimit(VectorCollection collection) {
        int limit;
        if (collection == VectorCollection.MEMORY) {
            limit = memoryRecallLimit;
        } else if (collection == VectorCollection.DIARY) {
            limit = diaryRecallLimit;
        } else {
            limit = loreRecallLimit;
        }
        // Milvus 的 topK 必须为正数，配置成 0 时兜底 1
        return Math.max(1, limit);
    }

    private boolean isDegraded() {
        long until = degradedUntil;
        return until > 0 && System.currentTimeMillis() < until;
    }

    private void markDegraded(Exception e) {
        degradedUntil = System.currentTimeMillis() + DEGRADE_COOLDOWN_MS;
        log.warn("Milvus 检索失败，{}s 内降级为 MySQL 全量检索: {}",
                DEGRADE_COOLDOWN_MS / 1000, e.getMessage());
    }
}
