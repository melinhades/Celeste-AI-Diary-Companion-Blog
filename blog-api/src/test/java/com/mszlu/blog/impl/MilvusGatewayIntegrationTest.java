package com.mszlu.blog.impl;

import com.mszlu.blog.service.vector.MilvusGateway;
import com.mszlu.blog.service.vector.MilvusScoredId;
import com.mszlu.blog.service.vector.VectorCollection;
import com.mszlu.blog.service.vector.VectorRecord;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 Milvus 的契约测试：验证「SDK 调用参数是否被服务端接受」——
 * 集合 schema、HNSW 索引参数、标量过滤表达式、upsert 覆盖语义、删除语义。
 * <p>
 * 这些是内存桩验证不了的部分（桩只保证逻辑语义），也是接向量库时最容易踩的地方：
 * VarChar 主键长度、表达式转义、索引 metric 与查询 metric 不一致导致报错。
 * <p>
 * 默认跳过。本地起好 Milvus 后执行：
 * <pre>
 * docker compose -f docker-compose.milvus.yml up -d
 * MILVUS_IT=true mvn -pl blog-api test -Dtest=MilvusGatewayIntegrationTest
 * </pre>
 * 测试结束会 drop 掉用到的集合，但这会连真实数据一起清掉——**只在空库或本地库上跑**。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "MILVUS_IT", matches = "true")
class MilvusGatewayIntegrationTest {

    private static final String USER_A = "it-user-a";
    private static final String USER_B = "it-user-b";
    private static final int DIM = 4;

    private SdkMilvusGateway gateway;

    @BeforeAll
    void setUp() {
        gateway = new SdkMilvusGateway("127.0.0.1", 19530, "", "", "", 5000,
                "COSINE", 16, 200, 64);
        // 上一轮可能残留维度不同的集合（换 embedding 模型后维度会变），先清干净
        for (VectorCollection collection : VectorCollection.values()) {
            gateway.dropCollection(collection);
        }
        assertTrue(gateway.ping(), "Milvus 未就绪：先执行 docker compose -f docker-compose.milvus.yml up -d");
    }

    @AfterAll
    void tearDown() {
        if (gateway == null) {
            return;
        }
        for (VectorCollection collection : VectorCollection.values()) {
            gateway.dropCollection(collection);
        }
        gateway.close();
    }

    @Test
    @DisplayName("集合可建、可写、可按相似度召回")
    void upsertAndSearch_roundTrip() {
        gateway.upsert(memory("m1", USER_A, new float[]{1f, 0f, 0f, 0f}));
        gateway.upsert(memory("m2", USER_A, new float[]{0.8f, 0.6f, 0f, 0f}));
        gateway.upsert(memory("m3", USER_A, new float[]{0f, 1f, 0f, 0f}));

        List<MilvusScoredId> hits = gateway.search(VectorCollection.MEMORY, USER_A,
                new float[]{1f, 0f, 0f, 0f}, 3);

        assertEquals(3, hits.size());
        assertEquals("m1", hits.get(0).getId());
        assertEquals("m2", hits.get(1).getId());
        // COSINE 下完全一致的向量相似度应接近 1
        assertEquals(1.0, hits.get(0).getSimilarity(), 1e-3);
    }

    @Test
    @DisplayName("user_id 标量过滤生效：查不到别的用户")
    void search_filtersByUser() {
        gateway.upsert(memory("a1", USER_A, new float[]{1f, 0f, 0f, 0f}));
        gateway.upsert(memory("b1", USER_B, new float[]{1f, 0f, 0f, 0f}));

        List<MilvusScoredId> hitsA = gateway.search(VectorCollection.MEMORY, USER_A,
                new float[]{1f, 0f, 0f, 0f}, 10);

        assertEquals(1, hitsA.size());
        assertEquals("a1", hitsA.get(0).getId());
    }

    @Test
    @DisplayName("upsert 同主键是覆盖不是新增")
    void upsert_overwritesSamePrimaryKey() {
        gateway.upsert(memory("dup", USER_A, new float[]{1f, 0f, 0f, 0f}));
        gateway.upsert(memory("dup", USER_A, new float[]{0f, 0f, 0f, 1f}));

        List<MilvusScoredId> hits = gateway.search(VectorCollection.MEMORY, USER_A,
                new float[]{0f, 0f, 0f, 1f}, 10);

        long dupCount = hits.stream().filter(hit -> "dup".equals(hit.getId())).count();
        assertEquals(1, dupCount, "同主键必须只有一条，否则重复记忆会挤占上下文");
    }

    @Test
    @DisplayName("按 refId 删除：同一篇日记的分片整组清掉，其他日记不动")
    void delete_byRefId() {
        gateway.upsert(chunk("c1", USER_A, "diary-1"));
        gateway.upsert(chunk("c2", USER_A, "diary-1"));
        gateway.upsert(chunk("c3", USER_A, "diary-2"));

        gateway.delete(VectorCollection.DIARY, USER_A, "diary-1");

        List<MilvusScoredId> hits = gateway.search(VectorCollection.DIARY, USER_A,
                new float[]{1f, 0f, 0f, 0f}, 10);
        assertEquals(1, hits.size());
        assertEquals("c3", hits.get(0).getId());
    }

    @Test
    @DisplayName("公共语料用空 user_id 隔离，普通用户搜不到也不污染")
    void lore_usesEmptyUserId() {
        VectorRecord lore = VectorRecord.forChunk(VectorCollection.LORE, null, "lore", null,
                "设定", "世界观的静态语料", System.currentTimeMillis(), new float[]{1f, 0f, 0f, 0f});
        lore.setId("lore-1");
        gateway.upsert(lore);

        List<MilvusScoredId> loreHits = gateway.search(VectorCollection.LORE, null,
                new float[]{1f, 0f, 0f, 0f}, 10);
        List<MilvusScoredId> userHits = gateway.search(VectorCollection.DIARY, USER_A,
                new float[]{1f, 0f, 0f, 0f}, 10);

        assertFalse(loreHits.isEmpty());
        assertEquals("lore-1", loreHits.get(0).getId());
        assertTrue(userHits.stream().noneMatch(hit -> "lore-1".equals(hit.getId())));
    }

    private VectorRecord memory(String id, String userId, float[] vector) {
        return VectorRecord.forMemory(id, userId, vector);
    }

    private VectorRecord chunk(String id, String userId, String refId) {
        VectorRecord record = VectorRecord.forChunk(VectorCollection.DIARY, userId, "diary", refId,
                "标题", "内容", System.currentTimeMillis(), new float[]{1f, 0f, 0f, 0f});
        record.setId(id);
        return record;
    }
}
