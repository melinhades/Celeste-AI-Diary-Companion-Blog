package com.mszlu.blog.impl;

import com.mszlu.blog.service.vector.VectorStore;
import com.mszlu.blog.vo.Result;
import com.mszlu.blog.vo.params.DiaryParam;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

/** 本地事务只提交日记、收据和清理意图。异步分析在提交后启动。 */
@Service
@Slf4j
public class DiaryWrites {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final VectorStore vectors;

    DiaryWrites(JdbcTemplate db, PlatformTransactionManager manager, VectorStore vectors) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.vectors = vectors;
    }

    private record Receipt(String fingerprint, String diaryId) { }

    public Result once(String user, DiaryParam input, Supplier<Result> write) {
        String key = input.getRequestId();
        if (key == null) return write.get();
        if (!key.matches("[a-z0-9-]{1,64}")) return Result.fail(400, "保存标识无效");
        String hash = DigestUtils.sha256Hex(com.alibaba.fastjson.JSON.toJSONString(
                new String[]{input.getId(), input.getTitle(), input.getContent(), input.getType()}));
        return tx.execute(status -> {
            // 同账号同键并发请求在唯一键上串行，首个事务回滚后下一次可正常接手。
            db.update("INSERT INTO ms_diary_receipt(user_id,request_id,fingerprint) VALUES(?,?,?) "
                    + "ON DUPLICATE KEY UPDATE request_id=request_id", user, key, hash);
            Receipt receipt = db.queryForObject("SELECT fingerprint,diary_id FROM ms_diary_receipt "
                    + "WHERE user_id=? AND request_id=? FOR UPDATE",
                    (rs, n) -> new Receipt(rs.getString(1), rs.getString(2)), user, key);
            if (!hash.equals(receipt.fingerprint())) return Result.fail(409, "保存标识已用于其他内容");
            if (receipt.diaryId() != null) {
                return exists(user, receipt.diaryId()) ? Result.success(receipt.diaryId())
                        : Result.fail(409, "原日记已删除");
            }
            Result result = write.get();
            if (!result.isSuccess()) {
                status.setRollbackOnly();
                return result;
            }
            db.update("UPDATE ms_diary_receipt SET diary_id=? WHERE user_id=? AND request_id=?",
                    result.getData(), user, key);
            return result;
        });
    }

    private boolean exists(String user, String id) {
        return !db.queryForList("SELECT id FROM ms_diary WHERE user_id=? AND id=? FOR UPDATE",
                String.class, user, id).isEmpty();
    }

    // 嵌入计算在锁外完成。仅替换阶段持有行锁，删除提交后迟到的任务不能再写入。
    public void replaceIfPresent(String user, String id, Runnable replace) {
        tx.executeWithoutResult(status -> {
            if (exists(user, id)) replace.run();
        });
    }

    public void delete(String user, String id) {
        Boolean removed = tx.execute(status -> {
            if (db.update("DELETE FROM ms_diary WHERE user_id=? AND id=?", user, id) == 0) return false;
            db.update("DELETE FROM ms_document_chunk WHERE user_id=? AND ref_id=? AND source='diary'", user, id);
            db.update("DELETE FROM ms_memory WHERE user_id=? AND source_diary_id=?", user, id);
            db.update("INSERT INTO ms_diary_cleanup(user_id,diary_id) VALUES(?,?)", user, id);
            return true;
        });
        if (Boolean.TRUE.equals(removed)) cleanup(user, id);
    }

    private record Pending(String user, String id) { }

    @Scheduled(initialDelay = 60000, fixedDelay = 60000)
    public void retry() {
        for (Pending item : db.query("SELECT user_id,diary_id FROM ms_diary_cleanup "
                + "WHERE retry_at<=? ORDER BY retry_at LIMIT 50",
                (rs, n) -> new Pending(rs.getString(1), rs.getString(2)), System.currentTimeMillis())) {
            cleanup(item.user(), item.id());
        }
    }

    private void cleanup(String user, String id) {
        try {
            vectors.purgeDiary(user, id);
            db.update("DELETE FROM ms_diary_cleanup WHERE user_id=? AND diary_id=?", user, id);
        } catch (RuntimeException failure) {
            log.warn("日记索引清理待重试 diaryId={} error={}", id, failure.getClass().getSimpleName());
            db.update("UPDATE ms_diary_cleanup SET retry_at=? WHERE user_id=? AND diary_id=?",
                    System.currentTimeMillis() + 60000, user, id);
        }
    }
}
