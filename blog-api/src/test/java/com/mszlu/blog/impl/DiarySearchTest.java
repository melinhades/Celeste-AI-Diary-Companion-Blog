package com.mszlu.blog.impl;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.mszlu.blog.dao.mapper.DiaryMapper;
import com.mszlu.blog.dao.pojo.Diary;
import com.mszlu.blog.dao.pojo.SysUser;
import com.mszlu.blog.utils.UserThreadLocal;
import com.mszlu.blog.vo.params.DiarySearchParam;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class DiarySearchTest {
    @Test
    void filtersBeforePagingAndSortsByOriginalDateThenId() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        var cfg = new MybatisConfiguration(new Environment("test", new JdbcTransactionFactory(), ds));
        var paging = new MybatisPlusInterceptor();
        paging.addInnerInterceptor(new PaginationInnerInterceptor());
        cfg.addInterceptor(paging);
        cfg.addMapper(DiaryMapper.class);
        var factory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        try (var session = factory.openSession(); var sql = session.getConnection().createStatement()) {
            sql.execute("CREATE TABLE diary(id VARCHAR PRIMARY KEY,user_id VARCHAR,type VARCHAR,title VARCHAR,"
                    + "content VARCHAR,emotion VARCHAR,emotion_detail VARCHAR,create_date TIMESTAMP,update_date TIMESTAMP)");
            sql.execute("INSERT INTO diary(id,user_id,type,title,content,create_date,update_date) "
                    + "SELECT CAST(100+x AS VARCHAR),'A','day','%_', '',TIMESTAMP '2025-01-01 00:00:00',NULL FROM SYSTEM_RANGE(1,50)");
            sql.execute("INSERT INTO diary(id,user_id,type,title,content,create_date,update_date) VALUES "
                    + "('100','A','day','','%_','2024-12-31','2026-01-01'),"
                    + "('200','B','day','','%_','2025-01-01',NULL),"
                    + "('201','A','dream','','%_','2025-01-01',NULL),"
                    + "('202','A','day','','abc','2025-01-01',NULL),"
                    + "('203','A','day','','%_','2025-01-02',NULL),"
                    + "('204','A','day','','%_','2024-12-30',NULL)");
            var service = new DiaryServiceImpl();
            ReflectionTestUtils.setField(service, "diaryMapper", session.getMapper(DiaryMapper.class));
            var user = new SysUser();
            user.setId("A");
            UserThreadLocal.put(user);
            var q = new DiarySearchParam();
            q.setFrom(java.sql.Date.valueOf("2024-12-31").getTime());
            q.setUntil(java.sql.Date.valueOf("2025-01-02").getTime());
            q.setKeyword("%_");
            q.setPageSize(100);
            var first = (Map<?, ?>) service.search(q).getData();
            assertEquals(51L, first.get("total"));
            assertEquals(true, first.get("hasMore"));
            var rows = (List<?>) first.get("list");
            assertEquals(50, rows.size());
            assertEquals("150", ((Diary) rows.get(0)).getId());
            q.setPage(2);
            var second = (Map<?, ?>) service.search(q).getData();
            assertEquals(false, second.get("hasMore"));
            assertEquals("100", ((Diary) ((List<?>) second.get("list")).get(0)).getId());
            q.setFrom(q.getUntil());
            assertEquals(400, service.search(q).getCode());
        } finally {
            UserThreadLocal.remove();
        }
    }
}
