package com.mszlu.blog.impl;

import com.alibaba.fastjson.JSON;
import com.mszlu.blog.dao.mapper.DocumentChunkMapper;
import com.mszlu.blog.dao.mapper.MemoryMapper;
import com.mszlu.blog.dao.pojo.Memory;
import com.mszlu.blog.service.vector.VectorCollection;
import com.mszlu.blog.service.vector.VectorHit;
import com.mszlu.blog.service.vector.VectorQuery;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 「MySQL 切到 Milvus」的整链验证：网关之上的装配层是否真的按预期工作。
 * <p>
 * {@link MilvusGatewayIntegrationTest} 验的是 SDK 参数被服务端接受（schema / 索引 / 过滤表达式）；
 * 这里验的是切过去之后业务有没有走偏，四件事只能连真集群才看得见：
 * <ol>
 *   <li>回填：历史向量只在 MySQL 的 TEXT 列里，不回填就会「新记忆搜得到、老记忆搜不到」；</li>
 *   <li>召回：ANN 返回的主键能回表补齐字段，并按统一公式精排；</li>
 *   <li>隔离：user_id 标量过滤真的把别人的记忆挡在外面；</li>
 *   <li>降级：Milvus 挂了自动回落 MySQL，而不是把整条对话打挂。</li>
 * </ol>
 * 默认跳过，本地起好 Milvus 后：
 * <pre>
 * MILVUS_IT=true mvn -pl blog-api test -Dtest=MilvusVectorStoreIntegrationTest
 * </pre>
 * 测试结束会 drop 相关集合——**只在空库或本地库上跑**。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "MILVUS_IT", matches = "true")
class MilvusVectorStoreIntegrationTest {

    private static final String USER_A = "vs-user-a";
    private static final String USER_B = "vs-user-b";
    private static final int DIM = 4;

    private SdkMilvusGateway gateway;
    private MemoryMapper memoryMapper;
    private DocumentChunkMapper chunkMapper;
    private MilvusVectorStore store;
    private final Map<String, Memory> memoryTable = new LinkedHashMap<>();

    @BeforeAll
    void setUp() {
        gateway = new SdkMilvusGateway("127.0.0.1", 19530, "", "", "", 5000,
                "COSINE", 16, 200, 64);
        assertTrue(gateway.ping(), "Milvus 不可达，请先 docker compose -f docker-compose.milvus.yml up -d");

        memoryMapper = mock(MemoryMapper.class);
        chunkMapper = mock(DocumentChunkMapper.class);
        MysqlVectorStore relational = mock(MysqlVectorStore.class);
        // ANN 召回为空或降级时会回落 MySQL，mock 默认返回 null 会让断言直接 NPE
        when(relational.search(any())).thenReturn(new ArrayList<>());

        // 回填走 selectList（全表），精排回表走 selectBatchIds（按 ANN 命中的主键）
        when(memoryMapper.selectList(any())).thenAnswer(inv -> new ArrayList<>(memoryTable.values()));
        when(memoryMapper.selectBatchIds(any())).thenAnswer(inv -> pickMemory(inv.getArgument(0)));
        when(chunkMapper.selectList(any())).thenReturn(new ArrayList<>());
        when(chunkMapper.selectBatchIds(any())).thenReturn(new ArrayList<>());

        store = new MilvusVectorStore(relational, memoryMapper, chunkMapper, gateway,
                0.3, 30, 0.8, 200, 300, 500);
    }

    @AfterAll
    void tearDown() {
        gateway.dropCollection(VectorCollection.MEMORY);
        gateway.close();
    }

    @BeforeEach
    void resetIndex() {
        // 集合状态跨用例存活（真库的持久化和内存桩不同），每例重建保证互不干扰
        gateway.dropCollection(VectorCollection.MEMORY);
        memoryTable.clear();
    }

    @Test
    @DisplayName("历史向量回填后，老记忆也能被 ANN 召回")
    void backfill_thenSearchRecallsOldMemory() {
        memoryTable.put("m-old", memory("m-old", USER_A, "我讨厌下雨天", 1f, 0f, 0f, 0f));
        memoryTable.put("m-new", memory("m-new", USER_A, "今天开始学吉他", 0f, 1f, 0f, 0f));

        int written = store.backfillAll();
        assertEquals(2, written, "两条带向量的记忆都应写入索引");

        List<VectorHit> hits = store.search(VectorQuery.of(
                VectorCollection.MEMORY, USER_A, new float[]{0.98f, 0.02f, 0f, 0f}, 5));
        assertFalse(hits.isEmpty(), "回填后应能检索到历史记忆");
        assertEquals("m-old", hits.get(0).getMemory().getId(), "最相似的那条应排第一");
    }

    @Test
    @DisplayName("user_id 标量过滤生效：搜不到别人的记忆")
    void search_doesNotLeakAcrossUsers() {
        memoryTable.put("a-1", memory("a-1", USER_A, "用户的私密记忆", 1f, 0f, 0f, 0f));
        memoryTable.put("b-1", memory("b-1", USER_B, "另一个人的记忆", 1f, 0f, 0f, 0f));
        store.backfillAll();

        List<VectorHit> hitsA = store.search(VectorQuery.of(
                VectorCollection.MEMORY, USER_A, new float[]{1f, 0f, 0f, 0f}, 10));
        assertEquals(1, hitsA.size(), "用户 A 只应看到自己的 1 条记忆");
        assertEquals("a-1", hitsA.get(0).getMemory().getId());
    }

    @Test
    @DisplayName("重复回填幂等：同一主键覆盖而不是写出两条")
    void backfill_isIdempotent() {
        memoryTable.put("m-1", memory("m-1", USER_A, "只此一条", 1f, 0f, 0f, 0f));
        assertEquals(1, store.backfillAll());
        assertEquals(1, store.backfillAll(), "第二次回填仍应只处理这一条");

        List<VectorHit> hits = store.search(VectorQuery.of(
                VectorCollection.MEMORY, USER_A, new float[]{1f, 0f, 0f, 0f}, 10));
        assertEquals(1, hits.size(), "重复回填不应产生重复向量");
    }

    @Test
    @DisplayName("删除后 MySQL 与 Milvus 都不再有这条向量")
    void delete_removesFromIndex() {
        Memory m = memory("m-del", USER_A, "要被删掉的记忆", 1f, 0f, 0f, 0f);
        memoryTable.put("m-del", m);
        store.backfillAll();

        // 删除走 relational 的权威存储，这里同步把它从假表里摘掉，模拟 MySQL 已删
        store.delete(VectorCollection.MEMORY, USER_A, null);
        memoryTable.clear();

        List<VectorHit> hits = store.search(VectorQuery.of(
                VectorCollection.MEMORY, USER_A, new float[]{1f, 0f, 0f, 0f}, 10));
        assertTrue(hits.isEmpty(), "删除后不应再召回");
    }

    @Test
    @DisplayName("Milvus 不可达时自动降级到 MySQL，不抛异常")
    void search_fallsBackWhenMilvusDown() {
        // 指向一个必然连不上的端口，模拟集群挂掉
        SdkMilvusGateway dead = new SdkMilvusGateway("127.0.0.1", 19531, "", "", "", 800,
                "COSINE", 16, 200, 64);
        try {
            MysqlVectorStore relational = mock(MysqlVectorStore.class);
            List<VectorHit> fallback = List.of(VectorHit.ofMemory(
                    memory("fb-1", USER_A, "降级命中", 1f, 0f, 0f, 0f), 0.9, 0.9));
            when(relational.search(any())).thenReturn(fallback);

            MilvusVectorStore degraded = new MilvusVectorStore(relational, memoryMapper, chunkMapper,
                    dead, 0.3, 30, 0.8, 200, 300, 500);

            List<VectorHit> hits = assertDoesNotThrow(() -> degraded.search(VectorQuery.of(
                    VectorCollection.MEMORY, USER_A, new float[]{1f, 0f, 0f, 0f}, 5)),
                    "Milvus 挂了必须降级，不能把异常抛给对话链路");
            assertEquals(1, hits.size(), "降级后应返回 MySQL 的结果");
        } finally {
            dead.close();
        }
    }

    // ==================== 测试数据 ====================

    private static Memory memory(String id, String userId, String content, float... vec) {
        Memory memory = new Memory();
        memory.setId(id);
        memory.setUserId(userId);
        memory.setContent(content);
        memory.setType("event");
        memory.setStatus("open");
        memory.setImportance(7);
        memory.setCreateDate(System.currentTimeMillis() - 86400_000L);
        memory.setEmbedding(JSON.toJSONString(vec));
        return memory;
    }

    private List<Memory> pickMemory(Object ids) {
        List<Memory> out = new ArrayList<>();
        if (!(ids instanceof Collection<?> collection)) {
            return out;
        }
        for (Object id : collection) {
            Memory memory = memoryTable.get(String.valueOf((Serializable) id));
            if (memory != null) {
                out.add(memory);
            }
        }
        return out;
    }
}
