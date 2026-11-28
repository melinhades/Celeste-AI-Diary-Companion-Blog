package com.mszlu.blog.impl;

import com.mszlu.blog.dao.mapper.DocumentChunkMapper;
import com.mszlu.blog.dao.mapper.MemoryMapper;
import com.mszlu.blog.dao.pojo.DocumentChunk;
import com.mszlu.blog.dao.pojo.Memory;
import com.mszlu.blog.service.vector.VectorCollection;
import com.mszlu.blog.service.vector.VectorHit;
import com.mszlu.blog.service.vector.VectorQuery;
import com.mszlu.blog.service.vector.VectorRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Milvus 两段式检索的行为契约。
 * <p>
 * 这里不连 Milvus（集群行为归集成测试），验证的是「换成向量库后业务语义不许变」：
 * 召回必须回表补全、融合打分必须和 MySQL 实现同口径、索引不可用必须能降级、
 * 索引写入失败不许影响业务写入。
 */
class MilvusVectorStoreTest {

    private static final String USER = "1";
    private static final double THRESHOLD = 0.3;

    @Mock
    private MysqlVectorStore relational;
    @Mock
    private MemoryMapper memoryMapper;
    @Mock
    private DocumentChunkMapper chunkMapper;

    private InMemoryMilvusGateway gateway;
    private MilvusVectorStore store;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        gateway = new InMemoryMilvusGateway();
        store = new MilvusVectorStore(relational, memoryMapper, chunkMapper, gateway,
                THRESHOLD, 30, 0.8, 200, 300, 500);
        when(memoryMapper.selectBatchIds(any())).thenReturn(Collections.emptyList());
        when(chunkMapper.selectBatchIds(any())).thenReturn(Collections.emptyList());
    }

    @Test
    @DisplayName("融合分决定排序：90 天前的高相似记忆应当输给刚发生的重要记忆")
    void rescore_appliesDecayAndImportance() {
        long now = System.currentTimeMillis();
        Memory stale = memory("a", now - TimeUnit.DAYS.toMillis(90), 1);
        Memory fresh = memory("b", now, 10);
        // 余弦分别是 0.9 和 0.6：如果不做衰减/重要性融合，安静的旧记忆会一直霸占上下文
        gateway.upsert(VectorRecord.forMemory("a", USER, new float[]{0.9f, 0.4359f}));
        gateway.upsert(VectorRecord.forMemory("b", USER, new float[]{0.6f, 0.8f}));
        when(memoryMapper.selectBatchIds(any())).thenReturn(Arrays.asList(stale, fresh));

        List<VectorHit> hits = store.search(VectorQuery.of(VectorCollection.MEMORY, USER, new float[]{1f, 0f}, 5));

        assertEquals(2, hits.size());
        assertEquals("b", hits.get(0).getId(), "新且重要的记忆必须排第一");
        assertTrue(hits.get(0).getScore() > hits.get(1).getScore());
        assertEquals(0.9, hits.get(1).getSimilarity(), 1e-3, "相似度本身仍是原始余弦，不能被融合分污染");
    }

    @Test
    @DisplayName("低于相似度阈值的命中直接丢弃，不进入排序")
    void search_dropsHitsBelowThreshold() {
        Memory weak = memory("weak", System.currentTimeMillis(), 5);
        gateway.upsert(VectorRecord.forMemory("weak", USER, new float[]{0.2f, 0.9798f}));
        when(memoryMapper.selectBatchIds(any())).thenReturn(Collections.singletonList(weak));

        List<VectorHit> hits = store.search(VectorQuery.of(VectorCollection.MEMORY, USER, new float[]{1f, 0f}, 5));

        assertTrue(hits.isEmpty(), "cos=0.2 低于阈值 0.3，不应返回");
    }

    @Test
    @DisplayName("Limit 生效：召回 3 条只返回 topN")
    void search_respectsLimit() {
        long now = System.currentTimeMillis();
        Memory m1 = memory("1", now, 5);
        Memory m2 = memory("2", now, 5);
        Memory m3 = memory("3", now, 5);
        gateway.upsert(VectorRecord.forMemory("1", USER, new float[]{0.9f, 0.4359f}));
        gateway.upsert(VectorRecord.forMemory("2", USER, new float[]{0.8f, 0.6f}));
        gateway.upsert(VectorRecord.forMemory("3", USER, new float[]{0.7f, 0.7141f}));
        when(memoryMapper.selectBatchIds(any())).thenReturn(Arrays.asList(m1, m2, m3));

        List<VectorHit> hits = store.search(VectorQuery.of(VectorCollection.MEMORY, USER, new float[]{1f, 0f}, 2));

        assertEquals(2, hits.size());
    }

    @Test
    @DisplayName("索引为空时回落 MySQL：刚切到 Milvus、历史向量尚未回填，不能出现召回为空")
    void search_emptyIndex_fallsBackToRelational() {
        VectorHit fallback = VectorHit.ofMemory(memory("legacy", System.currentTimeMillis(), 5), 0.8, 0.7);
        when(relational.search(any())).thenReturn(Collections.singletonList(fallback));

        List<VectorHit> hits = store.search(VectorQuery.of(VectorCollection.MEMORY, USER, new float[]{1f, 0f}, 5));

        assertEquals(1, hits.size());
        assertEquals("legacy", hits.get(0).getId());
        verify(relational).search(any());
    }

    @Test
    @DisplayName("Milvus 故障时降级到 MySQL，且冷却期内不再打 Milvus")
    void search_gatewayDown_degrades() {
        gatewayDownWithFallback();
        VectorQuery query = VectorQuery.of(VectorCollection.MEMORY, USER, new float[]{1f, 0f}, 5);

        List<VectorHit> first = store.search(query);
        int callsAfterFirst = gateway.searchCalls();
        List<VectorHit> second = store.search(query);

        assertEquals(1, first.size());
        assertEquals(1, second.size());
        assertEquals(1, callsAfterFirst, "首次失败后应立刻降级");
        assertEquals(1, gateway.searchCalls(), "冷却期内不应再访问 Milvus，避免每次请求都等超时");
        assertTrue(store.healthy(), "Milvus 不可用但 MySQL 可用，整体健康状态应为 true");
    }

    private void gatewayDownWithFallback() {
        gateway.setDown(true);
        when(relational.healthy()).thenReturn(true);
        when(relational.search(any()))
                .thenReturn(Collections.singletonList(
                        VectorHit.ofMemory(memory("fallback", System.currentTimeMillis(), 5), 0.9, 0.9)));
    }

    @Test
    @DisplayName("写入双写：MySQL 生成的主键必须回填后才能写进索引")
    void upsert_writesBothStoresWithGeneratedId() {
        doAnswer(invocation -> {
            VectorRecord record = invocation.getArgument(0);
            record.setId("generated-1");
            return null;
        }).when(relational).upsert(any());

        VectorRecord record = VectorRecord.forChunk(VectorCollection.DIARY, USER, "diary", "d1",
                "title", "content", System.currentTimeMillis(), new float[]{1f, 0f});
        store.upsert(record);

        verify(relational).upsert(any());
        assertTrue(gateway.bucket(VectorCollection.DIARY).containsKey("generated-1"),
                "分片主键由 MyBatis-Plus 生成，未回填的话索引里根本没有可用主键");
    }

    @Test
    @DisplayName("索引写入失败不影响业务写入：记忆必须照样记住，只是这次没有索引")
    void upsert_indexFailure_doesNotBreakWrite() {
        doAnswer(invocation -> {
            VectorRecord record = invocation.getArgument(0);
            record.setId("generated-2");
            return null;
        }).when(relational).upsert(any());
        gateway.setDown(true);

        store.upsert(VectorRecord.forChunk(VectorCollection.DIARY, USER, "diary", "d2",
                "title", "content", System.currentTimeMillis(), new float[]{1f, 0f}));

        verify(relational).upsert(any());
        assertTrue(gateway.bucket(VectorCollection.DIARY).isEmpty());
    }

    @Test
    @DisplayName("删除双删：MySQL 与索引都要清，否则残留向量会把已删除的日记召回回来")
    void delete_removesFromBothStores() {
        long now = System.currentTimeMillis();
        VectorRecord first = VectorRecord.forChunk(VectorCollection.DIARY, USER, "diary", "d1",
                "t", "c", now, new float[]{1f, 0f});
        first.setId("chunk-1");
        gateway.upsert(first);
        VectorRecord keep = VectorRecord.forChunk(VectorCollection.DIARY, USER, "diary", "d2",
                "t", "c", now, new float[]{1f, 0f});
        keep.setId("keep");
        gateway.upsert(keep);

        store.delete(VectorCollection.DIARY, USER, "d1");

        verify(relational).delete(VectorCollection.DIARY, USER, "d1");
        assertEquals(1, gateway.bucket(VectorCollection.DIARY).size());
        assertTrue(gateway.bucket(VectorCollection.DIARY).containsKey("keep"));
    }

    @Test
    @DisplayName("回填：把 MySQL 存量向量灌进索引，公共语料按无主用户归入 LORE")
    void backfillAll_movesExistingVectorsIntoIndex() {
        Memory memory = memory("m1", System.currentTimeMillis(), 5);
        memory.setUserId(USER);
        memory.setEmbedding("[1.0,0.0]");
        when(memoryMapper.selectList(any())).thenReturn(Collections.singletonList(memory));

        DocumentChunk lore = new DocumentChunk();
        lore.setId("c1");
        lore.setUserId(null);
        lore.setSource("lore");
        lore.setEmbedding("[0.0,1.0]");
        when(chunkMapper.selectList(any())).thenReturn(Collections.singletonList(lore));

        int count = store.backfillAll();

        assertEquals(2, count);
        assertEquals(1, gateway.bucket(VectorCollection.MEMORY).size());
        assertEquals(1, gateway.bucket(VectorCollection.LORE).size());
        assertEquals(0, gateway.bucket(VectorCollection.DIARY).size());
    }

    @Test
    @DisplayName("无向量的行跳过回填，不产生半条脏数据")
    void backfillAll_skipsRowsWithoutEmbedding() {
        Memory broken = memory("m2", System.currentTimeMillis(), 5);
        broken.setEmbedding("not-a-json");
        when(memoryMapper.selectList(any())).thenReturn(Collections.singletonList(broken));
        when(chunkMapper.selectList(any())).thenReturn(Collections.emptyList());

        assertEquals(0, store.backfillAll());
        assertTrue(gateway.bucket(VectorCollection.MEMORY).isEmpty());
    }

    @Test
    @DisplayName("空查询直接返回空，不触碰任何存储")
    void search_nullVector_shortCircuits() {
        List<VectorHit> hits = store.search(VectorQuery.of(VectorCollection.MEMORY, USER, null, 5));

        assertTrue(hits.isEmpty());
        assertEquals(0, gateway.searchCalls());
        verify(relational, never()).search(any());
    }

    @Test
    @DisplayName("LORE 不随时间衰减：公共设定只按相似度排序")
    void search_loreDoesNotDecay() {
        long ancient = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(3650);
        DocumentChunk lore = new DocumentChunk();
        lore.setId("l1");
        lore.setSource("lore");
        lore.setCreateDate(ancient);
        lore.setEmbedding("[1.0,0.0]");
        VectorRecord loreRecord = VectorRecord.forChunk(VectorCollection.LORE, null, "lore", null,
                "t", "c", ancient, new float[]{1f, 0f});
        loreRecord.setId("l1");
        gateway.upsert(loreRecord);
        when(chunkMapper.selectBatchIds(any())).thenReturn(Collections.singletonList(lore));

        List<VectorHit> hits = store.search(VectorQuery.of(VectorCollection.LORE, null, new float[]{1f, 0f}, 0));

        assertEquals(1, hits.size());
        assertEquals(1.0, hits.get(0).getScore(), 1e-3, "十年前的世界观设定也不该衰减");
    }

    @Test
    @DisplayName("索引残留（MySQL 已删）的命中必须跳过，不能返回半截对象")
    void rescore_skipsDanglingIndexEntries() {
        gateway.upsert(VectorRecord.forMemory("ghost", USER, new float[]{1f, 0f}));
        when(memoryMapper.selectBatchIds(any())).thenReturn(Collections.emptyList());

        List<VectorHit> hits = store.search(VectorQuery.of(VectorCollection.MEMORY, USER, new float[]{1f, 0f}, 5));

        assertTrue(hits.isEmpty());
        assertFalse(hits.stream().anyMatch(hit -> "ghost".equals(hit.getId())));
    }

    private Memory memory(String id, long createDate, int importance) {
        Memory memory = new Memory();
        memory.setId(id);
        memory.setUserId(USER);
        memory.setImportance(importance);
        memory.setCreateDate(createDate);
        return memory;
    }
}
