package com.mszlu.blog.service.ai;

import java.util.ArrayList;
import java.util.List;

/**
 * 一轮「已完成」回复的可移植快照，用于把断流续读能力跨进程/重启保留下来。
 *
 * <p>进程内 {@link SseReplayBuffer} 已经处理了 LIVE（流还在写）与轮次校验；
 * 镜像只承担 DONE 那一半：一轮正常结束时把完整帧列表写一次外部存储，
 * 本地记录丢失（实例重启、请求打到另一个实例）时据此补发。</p>
 *
 * <p>刻意不持久化 LIVE 帧：那需要每帧一次外部写、还要处理多写者顺序，
 * 代价远高于「网络抖动几秒内重连」这个场景本身的价值。</p>
 *
 * <p>用独立的 {@link FrameDto} 而不是直接序列化 {@link SseReplayBuffer.Frame}：
 * 后者是不可变值对象、没有无参构造，交给通用 JSON 库反序列化会很脆。</p>
 */
public final class SseReplaySnapshot {

    private int turnId;
    private int nextSeq;
    private List<FrameDto> frames = new ArrayList<>();

    public SseReplaySnapshot() {
    }

    public int getTurnId() {
        return turnId;
    }

    public void setTurnId(int turnId) {
        this.turnId = turnId;
    }

    public int getNextSeq() {
        return nextSeq;
    }

    public void setNextSeq(int nextSeq) {
        this.nextSeq = nextSeq;
    }

    /** 返回副本：快照会被跨线程/跨实例读取，不能把内部可变的 List 直接交出去 */
    public List<FrameDto> getFrames() {
        return new ArrayList<>(frames);
    }

    public void setFrames(List<FrameDto> frames) {
        this.frames = frames == null ? new ArrayList<>() : new ArrayList<>(frames);
    }

    /** 可从 JSON 还原的帧 DTO */
    public static final class FrameDto {

        private int seq;
        private String event;
        private String data;

        public FrameDto() {
        }

        public FrameDto(int seq, String event, String data) {
            this.seq = seq;
            this.event = event;
            this.data = data;
        }

        public int getSeq() {
            return seq;
        }

        public void setSeq(int seq) {
            this.seq = seq;
        }

        public String getEvent() {
            return event;
        }

        public void setEvent(String event) {
            this.event = event;
        }

        public String getData() {
            return data;
        }

        public void setData(String data) {
            this.data = data;
        }
    }
}
