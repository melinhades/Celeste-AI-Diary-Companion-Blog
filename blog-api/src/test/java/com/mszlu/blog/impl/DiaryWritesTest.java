package com.mszlu.blog.impl;

import com.mszlu.blog.dao.mapper.DiaryMapper;
import com.mszlu.blog.dao.pojo.Diary;
import com.mszlu.blog.dao.pojo.SysUser;
import com.mszlu.blog.service.MemoryService;
import com.mszlu.blog.service.SysUserService;
import com.mszlu.blog.service.vector.VectorStore;
import com.mszlu.blog.utils.UserThreadLocal;
import com.mszlu.blog.vo.Result;
import com.mszlu.blog.vo.params.DiaryParam;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.UUID;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class DiaryWritesTest {
    private JdbcTemplate db;
    private DataSourceTransactionManager manager;
    private final VectorStore vectors = mock(VectorStore.class);
    private DiaryWrites writes;
    private final DiaryParam input = new DiaryParam();

    @BeforeEach
    void setup() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        manager = new DataSourceTransactionManager(ds);
        db = new JdbcTemplate(ds);
        new ResourceDatabasePopulator(new ClassPathResource("sql/diary-writes.sql")).execute(ds);
        db.execute("CREATE TABLE ms_diary(id VARCHAR PRIMARY KEY,user_id VARCHAR)");
        db.execute("CREATE TABLE ms_memory(id VARCHAR,user_id VARCHAR,source_diary_id VARCHAR)");
        db.execute("CREATE TABLE ms_document_chunk(ref_id VARCHAR,user_id VARCHAR, source VARCHAR)");
        writes = new DiaryWrites(db, manager, vectors);
        input.setRequestId("key-1");
        input.setContent("first");
    }

    @AfterEach
    void cleanup() {
        UserThreadLocal.remove();
        db.execute("SHUTDOWN");
    }

    @Test
    void lostResponseDoesNotRepeatInsertRewardOrIndexing() {
        var service = new DiaryServiceImpl();
        var mapper = mock(DiaryMapper.class);
        var users = mock(SysUserService.class);
        var memory = mock(MemoryService.class);
        ReflectionTestUtils.setField(service, "diaryWrites", writes);
        ReflectionTestUtils.setField(service, "diaryMapper", mapper);
        ReflectionTestUtils.setField(service, "sysUserService", users);
        ReflectionTestUtils.setField(service, "memoryService", memory);
        ReflectionTestUtils.setField(service, "aiExecutor", mock(Executor.class));
        var user = new SysUser();
        user.setId("A");
        UserThreadLocal.put(user);
        when(mapper.insert(any(Diary.class))).thenAnswer(call -> {
            Diary diary = call.getArgument(0);
            diary.setId("7");
            return db.update("INSERT INTO ms_diary VALUES('7','A')");
        });
        service.save(input);
        assertEquals("7", service.save(input).getData());
        verify(users).grantDiaryBerry("A");
        verify(memory).extractDiaryAsync("A", "7", "first");
        verify(memory).chunkDiary("A", "7", null, "first");
        input.setContent("different");
        assertEquals(409, service.save(input).getCode());
        assertTrue(writes.once("B", input, () -> Result.success("8")).isSuccess());
        input.setId("7");
        input.setRequestId("edit-1");
        assertFalse(writes.once("A", input, () -> Result.fail(404, "missing")).isSuccess());
        assertTrue(writes.once("A", input, () -> Result.success("7")).isSuccess());
        assertEquals("7", writes.once("A", input, () -> fail("duplicate edit")).getData());
    }

    @Test
    void pausedSavePersistsWithoutAiIndexing() {
        var service = new DiaryServiceImpl();
        var mapper = mock(DiaryMapper.class);
        var memory = mock(MemoryService.class);
        ReflectionTestUtils.setField(service, "diaryWrites", writes);
        ReflectionTestUtils.setField(service, "diaryMapper", mapper);
        ReflectionTestUtils.setField(service, "sysUserService", mock(SysUserService.class));
        ReflectionTestUtils.setField(service, "memoryService", memory);
        ReflectionTestUtils.setField(service, "aiExecutor", mock(Executor.class));
        var user = new SysUser();
        user.setId("A");
        UserThreadLocal.put(user);
        input.setPauseCompanion(true);
        when(mapper.insert(any(Diary.class))).thenAnswer(call -> {
            Diary diary = call.getArgument(0);
            diary.setId("7");
            return db.update("INSERT INTO ms_diary VALUES('7','A')");
        });
        assertEquals("7", service.save(input).getData());
        verify(memory, never()).extractDiaryAsync(anyString(), anyString(), anyString());
        verify(memory, never()).chunkDiary(anyString(), anyString(), any(), anyString());
        assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM ms_diary", Integer.class));
    }

    @Test
    void deletionSurvivesIndexOutageAndRestart() {
        db.update("INSERT INTO ms_diary VALUES('7','A'),('8','B')");
        db.update("INSERT INTO ms_document_chunk VALUES('7','A','diary'),('8','B','diary')");
        doThrow(new IllegalStateException()).doNothing().when(vectors).purgeDiary("A", "7");
        db.update("INSERT INTO ms_memory VALUES('m1','A','7'),('m2','B','8')");
        writes.delete("B", "7");
        assertEquals(2, db.queryForObject("SELECT COUNT(*) FROM ms_diary", Integer.class));
        writes.delete("A", "7");
        writes.delete("A", "7");
        assertEquals("B", db.queryForObject("SELECT user_id FROM ms_document_chunk", String.class));
        assertEquals("B", db.queryForObject("SELECT user_id FROM ms_memory", String.class));
        assertEquals(1, db.update("UPDATE ms_diary_cleanup SET retry_at=0"));
        var restarted = new DiaryWrites(db, manager, vectors);
        restarted.replaceIfPresent("A", "7", () -> fail("late write"));
        restarted.retry();
        verify(vectors, times(2)).purgeDiary("A", "7");
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM ms_diary_cleanup", Integer.class));
    }
}
