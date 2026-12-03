package com.mszlu.blog.impl;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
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
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 向量存储的 MySQL 实现：向量以 JSON 数组字符串存在 TEXT 列，检索时全量取数 + 内存余弦。
 * <p>
 * 这里原样保留改造前的行为（SQL 取数、召回上限、时间衰减、重要性融合、VEC_CACHE 策略），
 * 作为接入 Milvus 前的基线实现。
 */
@Component
@Slf4j
public class MysqlVectorStore implements VectorStore {

    /**
     * 每个用户的向量缓存，key = 用户ID（lore 用 "__lore__"），value = 该用户的整片缓存。
     * 过期与失效都按这个 key 整片处理，避免同一用户出现部分新、部分旧的向量。
     */
    private final ConcurrentHashMap<String, CacheBucket> VEC_CACHE = new ConcurrentHashMap<>();

    /**
     * 缓存 TTL：30 分钟（从整片缓存创建时算起，超时后整片丢弃并重新解析）。
     * <p>
     * 原值 10 分钟太短：一次全量重解析要 400ms 以上（上千行 × 1024 维 JSON），
     * 而向量的「语义」几乎不会变——分片内容变了是新 id 新行，记忆向量只在
     * reindex 时更新（那条路径会精确摘掉自己）。所以让它多活 20 分钟，
     * 换的是几乎每轮对话都命中缓存。
     */
    private static final long CACHE_TTL_MS = 30 * 60 * 1000L;

    /**
     * 缓存片（每用户一片）数量上限。
     * <p>
     * 原来 {@code VEC_CACHE} 只增不减：只有 invalidate 才删、TTL 只在被访问时检查，
     * 一个长期不再登录的用户会永久占着一片（里面是全量 1024 维向量）。用户量上来后
     * 这就是一条只涨不落的内存曲线。超过上限先淘汰过期片，再淘汰最久未访问的。
     */
    static final int MAX_CACHED_USERS = 512;

    /**
     * 单次检索允许从库里取的最大候选行数。
     * <p>
     * {@code rag.recall.*} 是给人调的，但拼进 {@code limit} 之后一旦填错（比如多写一个 0）
     * 就会一次性把上万行 1024 维 JSON 全解析进内存，请求直接卡死。这里做硬兜底：
     * 配置值再大也只取到这个上限，并把实际生效值打出来便于发现配置写错。
     */
    static final int MAX_CANDIDATES_PER_SEARCH = 2_000;

    /** 缓存命中/未命中计数：只用于排障与测试断言，不参与检索逻辑 */
    private final AtomicLong cacheHit = new AtomicLong();
    private final AtomicLong cacheMiss = new AtomicLong();

    /** 候选上限被钳制过只提示一次，避免每轮对话刷 WARN */
    private static final AtomicBoolean LIMIT_CLAMP_WARNED = new AtomicBoolean();

    /** 单个用户的向量缓存片：一份向量表 + 这片缓存的创建时间 */
    private static final class CacheBucket {

        private final ConcurrentHashMap<String, float[]> vectors = new ConcurrentHashMap<>();
        private final long loadedAt = System.currentTimeMillis();
        /** 最近一次被检索命中/写入的时间，供容量淘汰挑最旧的片 */
        private volatile long lastAccess = loadedAt;

        private boolean expired(long nowMs) {
            return nowMs - loadedAt > CACHE_TTL_MS;
        }

        private void touch(long nowMs) {
            lastAccess = nowMs;
        }
    }

    @Value("${rag.similarity-threshold:0.3}")
    private double similarityThreshold;

    @Value("${rag.decay-tau-days:30}")
    private int decayTauDays;

    /** 重要性融合下限：floor + (1-floor)·importance/10，1.0 表示忽略重要性 */
    @Value("${rag.importance-floor:0.8}")
    private double importanceFloor = 0.8;

    /** 单次检索从库里取的最大候选数（原写死 200 / 300 / 500） */
    @Value("${rag.recall.memory:200}")
    private int memoryRecallLimit;

    @Value("${rag.recall.diary:300}")
    private int diaryRecallLimit;

    @Value("${rag.recall.lore:500}")
    private int loreRecallLimit;

    @Autowired
    private MemoryMapper memoryMapper;

    @Autowired
    private DocumentChunkMapper chunkMapper;

    @Override
    public List<VectorHit> search(VectorQuery query) {
        if (query == null || query.getQueryVector() == null) {
            return new ArrayList<>();
        }
        long hitBefore = cacheHit.get();
        long missBefore = cacheMiss.get();
        try {
            return doSearch(query);
        } finally {
            // 只在 DEBUG 下打：这是排障用的归因信息（缓存到底有没有在起作用），不该进生产日志
            if (log.isDebugEnabled()) {
                long hit = cacheHit.get() - hitBefore;
                long miss = cacheMiss.get() - missBefore;
                if (hit + miss > 0) {
                    log.debug("[向量缓存] 本次命中 {}/{}，累计命中率 {}%",
                            hit, hit + miss, hitRatePercent());
                }
            }
        }
    }

    private List<VectorHit> doSearch(VectorQuery query) {
        List<VectorHit> hits;
        VectorCollection collection = query.getCollection();
        if (collection == VectorCollection.MEMORY) {
            hits = searchMemories(query);
        } else if (collection == VectorCollection.DIARY) {
            hits = searchDiaryChunks(query);
        } else if (collection == VectorCollection.LORE) {
            hits = searchLoreChunks(query);
        } else {
            return new ArrayList<>();
        }

        hits.sort(Comparator.comparingDouble(VectorHit::getScore).reversed());
        if (query.getLimit() > 0 && hits.size() > query.getLimit()) {
            return new ArrayList<>(hits.subList(0, query.getLimit()));
        }
        return hits;
    }

    /** 记忆：sim × 时间衰减（lastMentionedTime 优先）× 重要性融合 */
    private List<VectorHit> searchMemories(VectorQuery query) {
        LambdaQueryWrapper<Memory> pool = new LambdaQueryWrapper<>();
        pool.eq(Memory::getUserId, query.getUserId());
        pool.isNotNull(Memory::getEmbedding);
        // 候选窗口必须按时间倒序：无 ORDER BY 的 LIMIT 返回的是物理顺序（最早写入的 N 条），
        // 用户记忆超过窗口后，新写的记忆永远进不了候选池，表现为"AI 记不住最近的事"。
        // orderBy 必须在 last() 之前，否则 limit 会拼在 order by 前面导致 SQL 语法错误。
        pool.orderByDesc(Memory::getCreateDate);
        pool.last("limit " + safeLimit(memoryRecallLimit, "memory"));

        List<VectorHit> hits = new ArrayList<>();
        for (Memory m : memoryMapper.selectList(pool)) {
            float[] v = cachedVec(query.getUserId(), m.getId(), m.getEmbedding());
            if (v == null) {
                continue;
            }
            double sim = RetrievalScorer.cosine(query.getQueryVector(), v);
            if (sim <= similarityThreshold) {
                continue;
            }
            double finalScore = RetrievalScorer.scoreMemory(m, sim, decayTauDays, importanceFloor,
                    System.currentTimeMillis());
            hits.add(VectorHit.ofMemory(m, sim, finalScore));
        }
        return hits;
    }

    /** 日记分片：sim × 时间衰减（与原实现一致，不按 source 过滤） */
    private List<VectorHit> searchDiaryChunks(VectorQuery query) {
        LambdaQueryWrapper<DocumentChunk> pool = new LambdaQueryWrapper<>();
        pool.eq(DocumentChunk::getUserId, query.getUserId());
        pool.isNotNull(DocumentChunk::getEmbedding);
        // 同上：按时间倒序取最近窗口，避免旧分片占满名额导致新日记检索不到
        pool.orderByDesc(DocumentChunk::getCreateDate);
        pool.last("limit " + safeLimit(diaryRecallLimit, "diary"));

        List<VectorHit> hits = new ArrayList<>();
        for (DocumentChunk c : chunkMapper.selectList(pool)) {
            float[] v = cachedVec(query.getUserId(), c.getId(), c.getEmbedding());
            if (v == null) {
                continue;
            }
            double sim = RetrievalScorer.cosine(query.getQueryVector(), v);
            if (sim <= similarityThreshold) {
                continue;
            }
            double finalScore = RetrievalScorer.scoreDiary(c, sim, decayTauDays, System.currentTimeMillis());
            hits.add(VectorHit.ofChunk(c, sim, finalScore));
        }
        return hits;
    }

    /** 公共设定：sim 直接用，公共设定不随时间过时 */
    private List<VectorHit> searchLoreChunks(VectorQuery query) {
        LambdaQueryWrapper<DocumentChunk> pool = new LambdaQueryWrapper<>();
        pool.isNull(DocumentChunk::getUserId);
        pool.eq(DocumentChunk::getSource, "lore");
        pool.isNotNull(DocumentChunk::getEmbedding);
        // lore 是公共设定，不随时间衰减，但同样要按写入时间倒序：
        // 无 ORDER BY 的 LIMIT 取的是物理顺序，新增设定永远排在后面进不了候选池。
        pool.orderByDesc(DocumentChunk::getCreateDate);
        pool.last("limit " + safeLimit(loreRecallLimit, "lore"));

        List<VectorHit> hits = new ArrayList<>();
        for (DocumentChunk c : chunkMapper.selectList(pool)) {
            float[] v = cachedVec(null, c.getId(), c.getEmbedding());
            if (v == null) {
                continue;
            }
            double sim = RetrievalScorer.cosine(query.getQueryVector(), v);
            if (sim <= similarityThreshold) {
                continue;
            }
            hits.add(VectorHit.ofChunk(c, sim, sim));
        }
        return hits;
    }

    @Override
    public void upsert(VectorRecord record) {
        if (record == null || record.getEmbedding() == null) {
            return;
        }
        if (record.getCollection() == VectorCollection.MEMORY) {
            // 记忆行由业务侧写入，这里只回填 embedding 列
            Memory update = new Memory();
            update.setEmbedding(JSON.toJSONString(record.getEmbedding()));
            LambdaQueryWrapper<Memory> wrapper = new LambdaQueryWrapper<>();
            wrapper.eq(Memory::getId, record.getId());
            memoryMapper.update(update, wrapper);
            // 同一 id 换了新向量（reindex）：缓存里那条已经不对了。只摘这一条，
            // 不用整片失效——整片会让下一次检索把上千行全部重解析。
            invalidate(record.getUserId(), record.getId());
            return;
        }
        // 分片类集合：一条记录即一条 DocumentChunk
        DocumentChunk chunk = new DocumentChunk();
        chunk.setId(record.getId());
        chunk.setUserId(record.getUserId());
        chunk.setSource(record.getSource());
        chunk.setRefId(record.getRefId());
        chunk.setTitle(record.getTitle());
        chunk.setContent(record.getContent());
        chunk.setEmbedding(JSON.toJSONString(record.getEmbedding()));
        chunk.setCreateDate(record.getCreateDate());
        // 分块元数据：召回时要靠 tokenCount 按预算拼上下文、靠 seqInDoc 告诉模型「第几段」，
        // 靠 headingPath 让 lore 的设定片段带上章节归属
        chunk.setHeadingPath(record.getHeadingPath());
        chunk.setContentHash(record.getContentHash());
        chunk.setTokenCount(record.getTokenCount());
        chunk.setSeqInDoc(record.getSeqInDoc());
        chunkMapper.insert(chunk);
        // 主键由 MyBatis-Plus 的 ASSIGN_ID 在 insert 时生成，必须回填给 record，
        // 否则索引层（Milvus）拿不到 id，写进去的向量无法回表。
        record.setId(chunk.getId());
        // 回填/重跑回填可能带着已有 id 覆盖写入，此时缓存里那条要摘掉（新 id 则本来就 miss）
        invalidate(record.getUserId(), chunk.getId());
    }

    @Override
    public void delete(VectorCollection collection, String userId, String refId) {
        if (collection == VectorCollection.MEMORY) {
            LambdaQueryWrapper<Memory> wrapper = new LambdaQueryWrapper<>();
            if (userId != null) {
                wrapper.eq(Memory::getUserId, userId);
            }
            if (refId != null) {
                wrapper.eq(Memory::getId, refId);
            }
            memoryMapper.delete(wrapper);
            return;
        }
        if (collection == VectorCollection.LORE) {
            LambdaQueryWrapper<DocumentChunk> wrapper = new LambdaQueryWrapper<>();
            wrapper.isNull(DocumentChunk::getUserId).eq(DocumentChunk::getSource, "lore");
            if (refId != null) {
                wrapper.eq(DocumentChunk::getRefId, refId);
            }
            chunkMapper.delete(wrapper);
            return;
        }
        // DIARY：与原实现一致，按 userId + refId 删除
        if (userId == null) {
            return;
        }
        LambdaQueryWrapper<DocumentChunk> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(DocumentChunk::getUserId, userId);
        if (refId != null) {
            wrapper.eq(DocumentChunk::getRefId, refId);
        }
        chunkMapper.delete(wrapper);
    }

    @Override
    public void invalidate(String userId) {
        // 不再对 null 直接 return：null 代表 lore 集合，cacheKeyOf 会映射到 "__lore__"
        VEC_CACHE.remove(cacheKeyOf(userId));
    }

    /**
     * 精确摘掉一条：只影响这一个 id，其余向量继续命中。
     * <p>
     * 缓存片不存在时什么都不做——不为一条失效去建一片空缓存。
     */
    @Override
    public void invalidate(String userId, String recordId) {
        if (recordId == null) {
            return;
        }
        CacheBucket bucket = VEC_CACHE.get(cacheKeyOf(userId));
        if (bucket != null) {
            bucket.vectors.remove(recordId);
        }
    }

    @Override
    public boolean healthy() {
        try {
            memoryMapper.selectList(new LambdaQueryWrapper<Memory>().last("limit 1"));
            return true;
        } catch (Exception e) {
            log.warn("向量存储健康检查失败: {}", e.getMessage());
            return false;
        }
    }

    /** 把 TEXT 列的 JSON 数组解析成向量；供索引回填等场景复用 */
    static float[] parseVec(String json) {
        try {
            JSONArray arr = JSON.parseArray(json);
            float[] out = new float[arr.size()];
            for (int i = 0; i < arr.size(); i++) {
                out[i] = arr.getFloatValue(i);
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 带缓存的向量解析：先查 VEC_CACHE[userId][recordId]，miss 才 parseVec 并回填。
     * 整片缓存超过 TTL 时按 userId 整片丢弃后重新加载，与 invalidate(userId) 的口径一致。
     * lore 公共知识库用固定 key "__lore__"，同样按 TTL 整片刷新。
     */
    private float[] cachedVec(String userId, String recordId, String json) {
        String cacheKey = cacheKeyOf(userId);
        long nowMs = System.currentTimeMillis();
        CacheBucket bucket = VEC_CACHE.get(cacheKey);
        if (bucket != null) {
            if (bucket.expired(nowMs)) {
                // 条件移除：只删自己读到的那片，避开并发下刚被重建的新片
                VEC_CACHE.remove(cacheKey, bucket);
                bucket = null;
            } else {
                float[] hit = bucket.vectors.get(recordId);
                if (hit != null) {
                    bucket.touch(nowMs);
                    cacheHit.incrementAndGet();
                    return hit;
                }
            }
        }
        float[] parsed = parseVec(json);
        if (parsed != null) {
            CacheBucket target = VEC_CACHE.computeIfAbsent(cacheKey, k -> new CacheBucket());
            target.vectors.put(recordId, parsed);
            target.touch(nowMs);
            cacheMiss.incrementAndGet();
            evictIfNeeded(nowMs);
        }
        return parsed;
    }

    /** lore 的 userId 是 null，缓存片用固定 key 归类 */
    private static String cacheKeyOf(String userId) {
        return (userId == null || userId.isEmpty()) ? "__lore__" : userId;
    }

    /**
     * 候选窗口兜底：把配置值钳制在 [1, {@link #MAX_CANDIDATES_PER_SEARCH}]。
     * <p>
     * 小于等于 0 时退回该集合的默认值（原来会直接拼出 {@code limit 0}，一条都取不到）；
     * 超上限时截断并只告警一次。正常配置下返回值与配置值完全相同，行为不变。
     */
    static int safeLimit(int configured, String collection) {
        if (configured <= 0) {
            return switch (collection) {
                case "memory" -> 200;
                case "diary" -> 300;
                default -> 500;
            };
        }
        if (configured <= MAX_CANDIDATES_PER_SEARCH) {
            return configured;
        }
        if (LIMIT_CLAMP_WARNED.compareAndSet(false, true)) {
            log.warn("rag.recall.{} = {} 超过单次检索上限 {}，已钳制；请检查配置是否多写了 0",
                    collection, configured, MAX_CANDIDATES_PER_SEARCH);
        }
        return MAX_CANDIDATES_PER_SEARCH;
    }

    /**
     * 缓存片容量兜底：超过 {@link #MAX_CACHED_USERS} 先清过期片，仍超则淘汰最久未访问的一片。
     * <p>
     * 与 {@link com.mszlu.blog.service.ai.SseReplayBuffer} 的淘汰口径一致，宁可误删一片
     * （下次检索最多重解析一次）也不能让进程内存随用户数无限增长。
     */
    private void evictIfNeeded(long nowMs) {
        if (VEC_CACHE.size() <= MAX_CACHED_USERS) {
            return;
        }
        VEC_CACHE.entrySet().removeIf(e -> e.getValue().expired(nowMs));
        // 循环压回上限内：一次只删一片的话，超限 N 片要等 N 次检索才收敛，
        // 期间内存一直是超的。当前用户的片刚 touch 过，不会被选为最旧。
        while (VEC_CACHE.size() > MAX_CACHED_USERS) {
            String oldestKey = null;
            long oldest = Long.MAX_VALUE;
            for (Map.Entry<String, CacheBucket> e : VEC_CACHE.entrySet()) {
                long access = e.getValue().lastAccess;
                if (access < oldest) {
                    oldest = access;
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey == null) {
                return;
            }
            VEC_CACHE.remove(oldestKey);
        }
    }

    /** 累计命中率（百分比，无数据时返回 0）：排障用，说明「缓存真在起作用」还是「每次都在重解析」 */
    long hitRatePercent() {
        long hit = cacheHit.get();
        long miss = cacheMiss.get();
        long total = hit + miss;
        return total == 0 ? 0 : hit * 100 / total;
    }

    /** 测试与排障用：{命中, 未命中}。生产路径不读它，避免把打点耦合进检索逻辑 */
    long[] cacheStats() {
        return new long[]{cacheHit.get(), cacheMiss.get()};
    }

    /** 时间衰减 / 重要性融合 / 余弦统一在 RetrievalScorer，离线调参用同一套公式 */
}
