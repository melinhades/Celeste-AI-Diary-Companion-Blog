package com.mszlu.blog.impl;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.mszlu.blog.dao.mapper.DocumentChunkMapper;
import com.mszlu.blog.dao.mapper.MemoryMapper;
import com.mszlu.blog.dao.pojo.DocumentChunk;
import com.mszlu.blog.dao.pojo.Memory;
import com.mszlu.blog.service.vector.VectorCollection;
import com.mszlu.blog.service.vector.VectorQuery;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 候选池的 SQL 契约测试。
 *
 * <p>背景：检索是「先从库里取一段候选 → 在 JVM 里算余弦」。候选池用
 * {@code last("limit N")} 截断，但<b>没有 ORDER BY</b>。MySQL 对无排序的 LIMIT
 * 返回的是物理/主键顺序，也就是最早写入的那 N 条。后果是用户记忆超过 N 条以后，
 * 新写的记忆永远进不了候选池——表现成「AI 记不住最近发生的事」，而且线上很难复现，
 * 因为小数据量下一切正常。</p>
 *
 * <p>这里不连数据库，直接断言传给 Mapper 的条件里必须带 ORDER BY。
 * 用 {@code getExpression().getOrderBy()} 而不是 {@code getSqlSegment()}，
 * 后者要解析 lambda 列名，依赖 MyBatis 的 TableInfo 初始化，纯单测里跑不起来。</p>
 */
class RagRecallWindowTest {

    private static final String USER_ID = "1";

    @Mock
    private MemoryMapper memoryMapper;
    @Mock
    private DocumentChunkMapper chunkMapper;

    private MysqlVectorStore store;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        store = new MysqlVectorStore();
        // MysqlVectorStore 的阈值/窗口都是 @Value 注入，单测里手动补齐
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
    @DisplayName("记忆候选池必须带 ORDER BY：否则窗口被最早的 N 条占满，新记忆永远召不回")
    void memoryCandidatePool_mustBeOrdered() {
        when(memoryMapper.selectList(any())).thenReturn(Collections.emptyList());

        store.search(VectorQuery.of(VectorCollection.MEMORY, USER_ID, new float[]{1.0f, 0.0f}, 5));

        assertHasOrderBy(captureWrapper(memoryMapper), "记忆");
    }

    @Test
    @DisplayName("日记分片候选池同样必须带 ORDER BY")
    void diaryCandidatePool_mustBeOrdered() {
        when(chunkMapper.selectList(any())).thenReturn(Collections.emptyList());

        store.search(VectorQuery.of(VectorCollection.DIARY, USER_ID, new float[]{1.0f, 0.0f}, 5));

        assertHasOrderBy(captureWrapper(chunkMapper), "日记分片");
    }

    /** 候选池一旦没有排序，容量上限就变成「只认最早的数据」，这是静默失效，必须拦在合入前 */
    private void assertHasOrderBy(Wrapper<?> wrapper, String what) {
        assertFalse(wrapper.getExpression().getOrderBy().isEmpty(),
                what + "候选池缺少 ORDER BY：无排序的 LIMIT 恒返回最早的 N 条，"
                        + "超出窗口的新数据将永远无法被检索到");
    }

    @SuppressWarnings("unchecked")
    private Wrapper<?> captureWrapper(MemoryMapper mapper) {
        ArgumentCaptor<Wrapper<Memory>> cap = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).selectList(cap.capture());
        return cap.getValue();
    }

    @SuppressWarnings("unchecked")
    private Wrapper<?> captureWrapper(DocumentChunkMapper mapper) {
        ArgumentCaptor<Wrapper<DocumentChunk>> cap = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).selectList(cap.capture());
        return cap.getValue();
    }
}
