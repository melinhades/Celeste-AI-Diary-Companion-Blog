package com.mszlu.blog.service.diarychat;

import com.mszlu.blog.dao.mapper.DiaryChatLogMapper;
import com.mszlu.blog.dao.pojo.DiaryChatLog;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/** Streamed replies need a persisted ID before done. Other logs can be written asynchronously. */
@Component
@Slf4j
public class DiaryChatLogService {

    @Autowired private DiaryChatLogMapper logMapper;

    /** 每轮 companionStream 收尾时调一次，异步落库 */
    public void write(DiaryChatLog logEntity) {
        if (logEntity == null) return;
        new Thread(() -> {
            try {
                if (logEntity.getCreatedAt() == null) logEntity.setCreatedAt(LocalDateTime.now());
                logMapper.insert(logEntity);
            } catch (Exception e) {
                // 日志写入失败不能影响主流程，只打 warn
                log.warn("日记对话日志落库失败 sessionId={}: {}", logEntity.getSessionId(), e.getMessage());
            }
        }).start();
    }

    /** 查询某用户某会话的历史日志（用于前端拉历史） */
    public java.util.List<DiaryChatLog> listByUserAndSession(String userId, String sessionId) {
        return logMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<DiaryChatLog>()
                        .eq("user_id", userId)
                        .eq("session_id", sessionId)
                        .orderByAsc("turn_id")
        );
    }

    public Long writeReply(DiaryChatLog reply) {
        try {
            if (reply.getCreatedAt() == null) reply.setCreatedAt(LocalDateTime.now());
            return logMapper.insert(reply) == 1 ? reply.getId() : null;
        } catch (RuntimeException e) {
            log.warn("Reply log unavailable: {}", e.getClass().getSimpleName());
            return null;
        }
    }

    public boolean recordFeedback(String userId, String sessionId, long replyId, String feedback, String reason) {
        return logMapper.rateReply(userId, sessionId, replyId, feedback, reason) == 1;
    }
}
