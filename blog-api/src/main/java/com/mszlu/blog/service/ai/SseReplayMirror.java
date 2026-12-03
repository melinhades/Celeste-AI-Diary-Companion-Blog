package com.mszlu.blog.service.ai;

/**
 * 断流续读快照的外部存储后端。
 *
 * <p>默认不装配任何实现（本地零依赖）；{@code sse.replay.mirror=redis} 时装配
 * {@link RedisSseReplayMirror}，让 SseReplayBuffer 在实例重启 / 多实例之间仍能补发
 * 已完成的回复。接口刻意只有「整轮保存 / 整轮读取 / 删除」三个动作，
 * 不暴露逐帧写入，避免把 LIVE 语义和并发顺序问题带进外部存储。</p>
 */
public interface SseReplayMirror {

    /** 一轮正常结束后保存完整快照；保存失败由实现自行降级为不抛 */
    void save(String userId, String sessionId, SseReplaySnapshot snapshot);

    /** 读取快照；不存在 / 已过期 / 反序列化失败一律返回 null */
    SseReplaySnapshot load(String userId, String sessionId);

    /** 新一轮开始或本轮作废时清掉旧快照 */
    void remove(String userId, String sessionId);
}
