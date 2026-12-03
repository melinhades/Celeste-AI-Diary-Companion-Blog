package com.mszlu.blog.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.mszlu.blog.config.MilvusEnabledCondition;
import com.mszlu.blog.dao.mapper.DocumentChunkMapper;
import com.mszlu.blog.dao.mapper.MemoryMapper;
import com.mszlu.blog.dao.pojo.DocumentChunk;
import com.mszlu.blog.dao.pojo.Memory;
import com.mszlu.blog.service.vector.VectorCollection;
import com.mszlu.blog.service.vector.VectorQuery;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 向量存储三处兜底的可复现断言：候选窗口钳制、缓存片容量上限、lore 候选排序；
 * 外加生产 Milvus 启用条件——开关打开但没配连接时必须退回 MySQL。
 */
class MysqlVectorStoreGuardTest {

    private static final String USER = "1";

    @Mock
    private MemoryMapper memoryMapper;
    @Mock
    private DocumentChunkMapper chunkMapper;

    private MysqlVectorStore store;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        store = new MysqlVectorStore();
        ReflectionTestUtils.setField(store, "memoryMapper", memoryMapper);
        ReflectionTestUtils.setField(store, "chunkMapper", chunkMapper);
        ReflectionTestUtils.setField(store, "similarityThreshold", 0.3);
        ReflectionTestUtils.setField(store, "decayTauDays", 30);
        ReflectionTestUtils.setField(store, "importanceFloor", 0.8);
        ReflectionTestUtils.setField(store, "memoryRecallLimit", 200);
        ReflectionTestUtils.setField(store, "diaryRecallLimit", 300);
        ReflectionTestUtils.setField(store, "loreRecallLimit", 500);
    }

    @Test
    @DisplayName("候选上限：配置写错成十万也只取到硬上限，0 则退回各集合默认值")
    void candidateLimitIsClamped() {
        assertEquals(2_000, MysqlVectorStore.safeLimit(100_000, "memory"));
        assertEquals(200, MysqlVectorStore.safeLimit(0, "memory"));
        assertEquals(300, MysqlVectorStore.safeLimit(-1, "diary"));
        assertEquals(500, MysqlVectorStore.safeLimit(0, "lore"));
        assertEquals(200, MysqlVectorStore.safeLimit(200, "memory"), "正常配置原样返回，行为不变");
        assertEquals(300, MysqlVectorStore.safeLimit(300, "diary"));
    }

    @Test
    @DisplayName("被钳制的配置真的进了 SQL：limit 2000，不是 limit 100000")
    void clampedLimitReachesSql() {
        ReflectionTestUtils.setField(store, "memoryRecallLimit", 100_000);
        when(memoryMapper.selectList(any())).thenReturn(Collections.emptyList());

        store.search(VectorQuery.of(VectorCollection.MEMORY, USER, new float[]{1.0f, 0.0f}, 5));

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<Wrapper<Memory>> cap =
                org.mockito.ArgumentCaptor.forClass(Wrapper.class);
        verify(memoryMapper).selectList(cap.capture());
        // last() 存在 AbstractWrapper 的 protected lastSql 字段里，Wrapper 接口没有 getter
        Object lastSql = ReflectionTestUtils.getField(cap.getValue(), "lastSql");
        assertTrue(String.valueOf(lastSql).contains("limit 2000"),
                "实际 lastSql：" + lastSql);
    }

    @Test
    @DisplayName("lore 候选池也必须按时间倒序，否则新增设定永远进不了窗口")
    void loreCandidatePoolIsOrdered() {
        when(chunkMapper.selectList(any())).thenReturn(Collections.emptyList());

        store.search(VectorQuery.of(VectorCollection.LORE, null, new float[]{1.0f, 0.0f}, 5));

        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<Wrapper<DocumentChunk>> cap =
                org.mockito.ArgumentCaptor.forClass(Wrapper.class);
        verify(chunkMapper).selectList(cap.capture());
        assertFalse(cap.getValue().getExpression().getOrderBy().isEmpty(),
                "lore 候选池缺少 ORDER BY");
    }

    @Test
    @DisplayName("缓存片容量：连续检索超上限个用户后，缓存片数仍被压在上限内")
    @SuppressWarnings("unchecked")
    void cacheBucketCountIsBounded() throws Exception {
        Field field = MysqlVectorStore.class.getDeclaredField("VEC_CACHE");
        field.setAccessible(true);
        Map<String, Object> cache = (Map<String, Object>) field.get(store);

        Memory m = new Memory();
        m.setId("m1");
        m.setUserId(USER);
        m.setContent("内容");
        m.setStatus("open");
        m.setImportance(5);
        m.setEmbedding("[1.0,0.0]");
        m.setCreateDate(System.currentTimeMillis());
        when(memoryMapper.selectList(any())).thenReturn(Collections.singletonList(m));

        int users = MysqlVectorStore.MAX_CACHED_USERS + 20;
        for (int i = 0; i < users; i++) {
            store.search(VectorQuery.of(VectorCollection.MEMORY, "u" + i,
                    new float[]{1.0f, 0.0f}, 5));
        }

        assertTrue(cache.size() <= MysqlVectorStore.MAX_CACHED_USERS,
                "缓存片数应被压回上限内，实际 " + cache.size() + " / 检索了 " + users + " 个用户");
        assertTrue(cache.size() > 0, "淘汰不能把缓存清空");
    }

    @Test
    @DisplayName("Milvus 启用条件：开关开但没配连接信息 -> 退回 MySQL")
    void milvusRequiresRealConnectionConfig() {
        MilvusEnabledCondition condition = new MilvusEnabledCondition();
        ConditionContext ctx = mock(ConditionContext.class);

        when(ctx.getEnvironment()).thenReturn(new MockEnvironment()
                .withProperty("rag.vector.store", "mysql"));
        assertFalse(condition.matches(ctx, null), "dev 默认 mysql 不该装配 Milvus");

        when(ctx.getEnvironment()).thenReturn(new MockEnvironment()
                .withProperty("rag.vector.store", "milvus")
                .withProperty("rag.milvus.host", "127.0.0.1")
                .withProperty("rag.milvus.token", ""));
        assertFalse(condition.matches(ctx, null), "只有回环地址 + 空 token 视为未配置");

        when(ctx.getEnvironment()).thenReturn(new MockEnvironment()
                .withProperty("rag.vector.store", "milvus")
                .withProperty("rag.milvus.host", "in03-xxx.cloud.zilliz.com")
                .withProperty("rag.milvus.token", "a-real-token"));
        assertTrue(condition.matches(ctx, null), "配齐云端地址与 token 才启用 Milvus");
    }

    @Test
    @DisplayName("缓存容器本身是并发安全的 Map")
    void cacheIsConcurrentMap() throws Exception {
        Field field = MysqlVectorStore.class.getDeclaredField("VEC_CACHE");
        field.setAccessible(true);
        assertTrue(field.get(store) instanceof ConcurrentHashMap);
        assertEquals(512, MysqlVectorStore.MAX_CACHED_USERS);
    }
}
