package com.mszlu.blog.service.ai.roundtable;

import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 一场圆桌会议的运行时状态（demo：纯内存，不落库）。
 * 由引擎线程驱动，SseEmitter 只负责把事件推给浏览器。
 */
@Data
public class RoundtableSession {

    /** 会议 id（前端插话/终止时带回） */
    private String id;
    /** 发起人用户 id（鉴权：只有本人能插话/终止） */
    private String userId;
    /** 发起人昵称（人类插话时显示的名字） */
    private String userNickname;
    private String topic;
    private int rounds;
    private long createdAt;

    /** RUNNING / FINISHED / ABORTED */
    private volatile String status = "RUNNING";

    /**
     * 是否公开可见：默认隐私（false）。
     * true 时才出现在他人 live 列表并允许他人 observe；由属主通过 POST /roundtable/{id}/public 切换。
     * 会议状态纯内存，该开关重启即失效（回到默认隐私）。
     */
    private volatile boolean publicVisible = false;
    private volatile boolean publicContextSafe;

    /** owner 的 SSE 连接是否还活着（断连则引擎停止） */
    private volatile boolean ownerConnected = true;

    /**
     * 引擎单次启动闸门：一场会议无论被多少个 SSE 连接（含浏览器自动重连）触发，
     * {@link RoundtableEngine#run} 只允许成功进入一次，杜绝重连导致整场讨论重播。
     */
    private final AtomicBoolean engineStarted = new AtomicBoolean(false);

    /** owner 连接代际：每次（重）连接 +1，旧连接的 cleanup 只有代际匹配才有权宣告 owner 断线 */
    private final AtomicInteger ownerGen = new AtomicInteger(0);

    /** 尝试成为本场引擎的唯一驱动者；返回 true 表示本次调用获得驱动权 */
    public boolean tryStartEngine() {
        return engineStarted.compareAndSet(false, true);
    }

    /** 登记一次新的 owner 连接，返回它的代际号（cleanup 时据此判断自己是否仍是当前连接） */
    public int attachOwner() {
        ownerConnected = true;
        return ownerGen.incrementAndGet();
    }

    /** 旧 owner 连接死亡时调用：只有它仍是最新连接才宣告断线，避免重连后被旧连接的 onError 误杀 */
    public void detachOwner(int gen) {
        if (gen == ownerGen.get()) ownerConnected = false;
    }

    /** 用户插话队列：引擎在每个发言间隙 drain */
    private final LinkedBlockingQueue<String> interjections = new LinkedBlockingQueue<>();

    /** 用户要求提前收尾：引擎在当前发言结束后进入主持总结 */
    private final AtomicBoolean stopRequested = new AtomicBoolean(false);

    /** 手写布尔 getter：Lombok 对 AtomicBoolean 字段只会生成 getStopRequested() */
    public boolean isStopRequested() {
        return stopRequested.get();
    }

    /** 逐字稿（按时间顺序，含主持/AI/人类） */
    private final List<Map<String, Object>> transcript = new ArrayList<>();

    /** 特殊音效冷却：speakerId → 上次触发时间戳（毫秒），同一角色两次触发之间需间隔 SFX_COOLDOWN_MS */
    private final Map<String, Long> sfxLastAt = new ConcurrentHashMap<>();

    /** 最终评分结果（finish 前填充） */
    private Map<String, Object> score;

    /** 事件扇出总线：owner + 观察者订阅 */
    private final SessionBus bus = new SessionBus(this);

    /** 累计发言数（含主持/AI/人类） */
    private int speechCount;

    /** 最近一次共识/分歧 pulse payload */
    private volatile Map<String, Object> lastPulse;

    /**
     * 滚动摘要（运行时，不落库）：掉出滑动窗口的旧发言被压缩成的短摘要，
     * 拼在每次发言 prompt 的讨论记录之前，让第 30 条发言还记得第 3 条立过的论点。
     */
    private volatile String rollingSummary = "";

    /** 已被摘要覆盖的 transcript 前缀长度（摘要只补增量，不重复压同一段） */
    private volatile int summarizedUpTo = 0;

    public void addSpeech(String speakerId, String name, String color, String role, String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("speakerId", speakerId);
        m.put("name", name);
        m.put("color", color);
        m.put("role", role); // host / ai / user
        m.put("content", content);
        m.put("ts", System.currentTimeMillis());
        transcript.add(m);
        speechCount++;
    }
}
