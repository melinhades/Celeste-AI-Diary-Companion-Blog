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
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 向量缓存的失效粒度。
 *
 * <p>背景：MySQL 实现的检索是「SQL 取候选行 → 把每行的 1024 维 JSON 解析成 float[] → 算余弦」。
 * 解析是纯 CPU、且占了检索耗时的一大半（上千行实测 400ms 以上），所以解析结果按
 * {@code userId → recordId → float[]} 缓存在进程内。</p>
 *
 * <p>原来的问题是失效粒度太粗：任何一次写入都调用 {@code invalidate(userId)}，
 * 把整片缓存丢掉。用户每存一次日记就会触发一次，于是那 400ms 从「偶尔付一次」
 * 变成「每存一次日记就付一次」。这里断言的正确语义是：</p>
 * <ul>
 *   <li>同一行向量没变 → 必须命中缓存（不是每次都重解析）；</li>
 *   <li>单条失效 → 只重解析那一条，其余继续命中；</li>
 *   <li>同一 id 换了新向量 → 缓存必须立刻作废，不能拿旧向量算相似度。</li>
 * </ul>
 */
class MysqlVectorStoreCacheTest {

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
        // 与生产一致：阈值 / 窗口都是 @Value 注入，单测里手动补齐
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
    @DisplayName("第二轮检索不再解析：命中数增加、未命中数不变")
    void secondSearchAllHits() {
        when(memoryMapper.selectList(any())).thenReturn(Collections.singletonList(
                memory("a", "[1.0,0.0]")));

        store.search(memoryQuery());
        long[] first = store.cacheStats();
        store.search(memoryQuery());
        long[] second = store.cacheStats();

        assertEquals(1, first[1], "首次检索必须解析一次");
        assertEquals(first[1], second[1], "第二轮不该再有解析");
        assertTrue(second[0] > first[0], "第二轮必须命中");
        assertEquals(50, store.hitRatePercent());
    }

    @Test
    @DisplayName("单条失效只重解析那一条：同 id 换了向量必须立刻生效，别的行继续命中")
    void invalidateSingleRecord() {
        Memory a = memory("a", "[1.0,0.0]");
        Memory b = memory("b", "[0.9,0.43589]");
        when(memoryMapper.selectList(any())).thenReturn(Arrays.asList(a, b));
        store.search(memoryQuery());
        long[] warm = store.cacheStats();

        // 库里 a 的向量被换成了正交方向，但缓存里还是旧的 [1,0]：
        // 这时检索仍会认为 a 相似度 1.0 —— 正是「缓存生效」的证明
        a.setEmbedding("[0.0,1.0]");
        List<VectorHit> cached = store.search(memoryQuery());
        assertEquals("a", cached.get(0).getId());
        assertEquals(1.0, cached.get(0).getSimilarity(), 1e-3);

        store.invalidate(USER, "a");
        // a 变成余弦 0，低于阈值被丢弃；b 仍在
        List<VectorHit> fresh = store.search(memoryQuery());
        long[] after = store.cacheStats();
        assertEquals(1, after[1] - warm[1], "只允许重新解析 a 这一条");
        assertEquals(1, fresh.size());
        assertEquals("b", fresh.get(0).getId());
    }

    @Test
    @DisplayName("整片失效：下一次检索全部重解析（留给真正的全量重建场景）")
    void invalidateWholeUser() {
        when(memoryMapper.selectList(any())).thenReturn(Arrays.asList(
                memory("a", "[1.0,0.0]"), memory("b", "[0.9,0.43589]")));
        store.search(memoryQuery());
        long[] warm = store.cacheStats();

        store.invalidate(USER);
        store.search(memoryQuery());
        long[] after = store.cacheStats();

        assertEquals(2, after[1] - warm[1], "整片失效后两条都要重新解析");
    }

    @Test
    @DisplayName("upsert 同一 id 会摘掉自己那条：reindex 回填后不能继续用旧向量")
    void upsertEvictsItsOwnRecord() {
        Memory a = memory("a", "[1.0,0.0]");
        Memory b = memory("b", "[0.9,0.43589]");
        when(memoryMapper.selectList(any())).thenReturn(Arrays.asList(a, b));
        store.search(memoryQuery());
        long[] warm = store.cacheStats();

        store.upsert(VectorRecord.forMemory("a", USER, new float[]{0.0f, 1.0f}));
        store.search(memoryQuery());
        long[] after = store.cacheStats();

        assertEquals(1, after[1] - warm[1], "只该重新解析被 upsert 的那一条");
        assertEquals(warm[0] + 1, after[0], "b 仍应命中");
    }

    @Test
    @DisplayName("lore 用固定缓存片：userId 为 null 也能整片失效")
    void loreBucketKeyedSeparately() {
        DocumentChunk lore = new DocumentChunk();
        lore.setId("l1");
        lore.setSource("lore");
        lore.setUserId(null);
        lore.setEmbedding("[1.0,0.0]");
        lore.setCreateDate(System.currentTimeMillis());
        when(chunkMapper.selectList(any())).thenReturn(Collections.singletonList(lore));

        VectorQuery query = VectorQuery.of(VectorCollection.LORE, null, new float[]{1.0f, 0.0f}, 5);
        store.search(query);
        long[] warm = store.cacheStats();
        store.search(query);
        long[] second = store.cacheStats();
        assertEquals(warm[1], second[1], "lore 第二轮也必须命中同一片缓存");

        store.invalidate(null);
        store.search(query);
        long[] after = store.cacheStats();
        assertEquals(1, after[1] - second[1], "invalidate(null) 必须能清掉 lore 片");
    }

    private VectorQuery memoryQuery() {
        return VectorQuery.of(VectorCollection.MEMORY, USER, new float[]{1.0f, 0.0f}, 5);
    }

    private Memory memory(String id, String embedding) {
        Memory m = new Memory();
        m.setId(id);
        m.setUserId(USER);
        m.setContent("内容" + id);
        m.setStatus("open");
        m.setImportance(5);
        m.setEmbedding(embedding);
        m.setCreateDate(System.currentTimeMillis());
        m.setLastMentionedTime(System.currentTimeMillis());
        return m;
    }
}
