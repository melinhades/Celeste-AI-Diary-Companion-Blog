package com.mszlu.blog.service.ai;

import com.alibaba.fastjson.JSON;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/**
 * 断流续读快照的 Redis 实现。
 *
 * <p>key 带 userId：sessionId 是前端生成的，两个用户撞上同一个字符串完全可能，
 * 不带用户就会把甲的半截回复发给乙。用 NUL 分隔，避免 ("ab","c") 与 ("a","bc") 撞键。</p>
 *
 * <p>Redis 只作「短时缓冲」，TTL 与进程内缓冲的保留期一致（5 分钟）。所有 Redis
 * 异常都吞掉并降级成「没有镜像」：断流续读是补救手段，不能因为缓存挂了让主流程失败。</p>
 */
@Component
@Slf4j
@ConditionalOnProperty(name = "sse.replay.mirror", havingValue = "redis")
public class RedisSseReplayMirror implements SseReplayMirror {

    private static final String KEY_PREFIX = "sse:replay:";
    private static final long RETENTION_MS = 5 * 60 * 1000L;

    private final StringRedisTemplate redis;

    @Value("${sse.replay.mirror-key-prefix:sse:replay:}")
    private String keyPrefix = KEY_PREFIX;

    public RedisSseReplayMirror(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public void save(String userId, String sessionId, SseReplaySnapshot snapshot) {
        if (snapshot == null) {
            return;
        }
        try {
            redis.opsForValue().set(key(userId, sessionId), JSON.toJSONString(snapshot),
                    RETENTION_MS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            log.debug("SSE 回放快照写入 Redis 失败，本次退化为纯进程内缓冲: {}", e.getMessage());
        }
    }

    @Override
    public SseReplaySnapshot load(String userId, String sessionId) {
        try {
            String raw = redis.opsForValue().get(key(userId, sessionId));
            if (raw == null || raw.isEmpty()) {
                return null;
            }
            return JSON.parseObject(raw, SseReplaySnapshot.class);
        } catch (Exception e) {
            log.debug("SSE 回放快照读取失败，按无记录处理: {}", e.getMessage());
            return null;
        }
    }

    @Override
    public void remove(String userId, String sessionId) {
        try {
            redis.delete(key(userId, sessionId));
        } catch (Exception e) {
            log.debug("SSE 回放快照删除失败，等待 TTL 自动过期: {}", e.getMessage());
        }
    }

    private String key(String userId, String sessionId) {
        String prefix = (keyPrefix == null || keyPrefix.isEmpty()) ? KEY_PREFIX : keyPrefix;
        return prefix + (userId == null ? "" : userId) + '\u0000'
                + (sessionId == null ? "" : sessionId);
    }

    /** 供测试确认保留期与进程内缓冲一致 */
    static long retentionMs() {
        return RETENTION_MS;
    }
}
