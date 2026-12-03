package com.mszlu.blog.service.ai;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 一轮回复在途帧的短时缓冲，用于「断流之后续读」。
 *
 * <p>要解决的是一个每天都在发生的场景：她在手机上边写边看回复，地铁进隧道网络抖一下，
 * 已经生成的那一百来字就没了——服务端其实还在继续生成，只是写不出去；
 * 客户端重连只能从头再等一次模型。缓冲区把已下发的帧按递增 {@code seq} 留住，
 * 客户端带 {@code afterSeq} 回来时只补发它没收到的那部分。
 *
 * <p>三条必须做对的语义：
 *
 * <ul>
 *   <li><b>不可回放要说清楚。</b> 记录过期、轮次已经换了、请求的位置早已被容量淘汰——
 *       这些都返回 {@link State#NONE} 加原因，而不是给一个「空列表」。
 *       空列表会被客户端理解成「你没有漏掉任何内容」，于是用户永远缺一截正文。</li>
 *   <li><b>轮次（turnId）必须一起校验。</b> 同一 session 的下一轮会把 seq 从 1 重新开始，
 *       客户端拿着上一轮的 afterSeq 来续传，拼出来的就是两块不同回复的碎片。</li>
 *   <li><b>只做短时缓冲，不做持久化。</b> 它是「网络抖动」的补丁，不是消息历史。
 *       消息本身早就落库了，这里存太久只会变成一份会过期的副本。</li>
 * </ul>
 */
@Component
public class SseReplayBuffer {

    /** 单轮最多留多少帧；一帧≈一句，400 句远超任何一轮真实回复 */
    static final int MAX_FRAMES_PER_TURN = 400;

    /** 同时保留多少个会话的缓冲；超出后先淘汰已结束且最久未访问的 */
    static final int MAX_SESSIONS = 512;

    /** 一轮结束后还能续读多久 */
    static final long RETENTION_MS = 5 * 60 * 1000L;

    public enum State {
        /** 不可续读：没有记录、已过期、或轮次不匹配。客户端应重新拉全量 */
        NONE,
        /** 流还在写，回放的是「目前为止」的部分 */
        LIVE,
        /** 流已结束，回放的是完整内容 */
        DONE
    }

    /** 一帧已下发的 SSE 事件 */
    public static final class Frame {

        private final int seq;

        private final String event;

        private final String data;

        Frame(int seq, String event, String data) {
            this.seq = seq;
            this.event = event;
            this.data = data;
        }

        public int seq() {
            return seq;
        }

        public String event() {
            return event;
        }

        public String data() {
            return data;
        }
    }

    /** 续读结果 */
    public static final class Replay {

        private final State state;

        private final int turnId;

        private final int nextSeq;

        private final List<Frame> frames;

        private final String reason;

        Replay(State state, int turnId, int nextSeq, List<Frame> frames, String reason) {
            this.state = state;
            this.turnId = turnId;
            this.nextSeq = nextSeq;
            this.frames = frames;
            this.reason = reason;
        }

        public State state() {
            return state;
        }

        public boolean available() {
            return state != State.NONE;
        }

        /** 客户端下次续读应带上的 afterSeq */
        public int nextSeq() {
            return nextSeq;
        }

        /** 返回副本：调用方拿去逐个写网络，不该持有并改动这个列表 */
        public List<Frame> frames() {
            return new ArrayList<>(frames);
        }

        /** 不可续读的原因，直接面向人（日志/调试用） */
        public String reason() {
            return reason;
        }

        public int turnId() {
            return turnId;
        }
    }

    /** 一轮的句柄 */
    public static final class Turn {

        private final Slot slot;

        private final int turnId;

        Turn(Slot slot, int turnId) {
            this.slot = slot;
            this.turnId = turnId;
        }

        public int turnId() {
            return turnId;
        }
    }

    private static final class Slot {

        /** userId + 分隔符 + sessionId 的拼接键，避免不同用户同名 session 串内容 */
        private final String key;

        /** 外部镜像需要分开的原始值；拼接键不可逆，不能靠拆 key 还原 */
        private final String userId;
        private final String sessionId;

        private int turnId;

        private int seq;

        /** 因容量被丢掉的帧数；用来判断 afterSeq 是否已经落在缺口里 */
        private int dropped;

        private boolean done;

        private long endedAt;

        private long lastTouch;

        private final Deque<Frame> frames = new ArrayDeque<>();

        Slot(String key, String userId, String sessionId) {
            this.key = key;
            this.userId = userId;
            this.sessionId = sessionId;
        }
    }

    private final Map<String, Slot> slots = new ConcurrentHashMap<>();

    private final LongSupplier clock;

    /**
     * 可选外部镜像：默认 null（本地零依赖）。装配 Redis 实现后，
     * 一轮结束时写一份 DONE 快照，本地记录丢失时据此补发。
     * 用 required=false 而不是构造器注入，保证「没配 Redis」时行为与改造前完全一致。
     */
    @Autowired(required = false)
    private SseReplayMirror mirror;

    public SseReplayBuffer() {
        this(System::currentTimeMillis);
    }

    /** 测试用：可注入时钟，把「5 分钟过期」验成确定行为而不是等 5 分钟 */
    SseReplayBuffer(LongSupplier clock) {
        this.clock = clock;
    }

    /** 测试用：注入镜像，验证跨实例/重启补发 */
    void setMirror(SseReplayMirror mirror) {
        this.mirror = mirror;
    }

    /**
     * 开始记录一轮。同一 session 的上一轮记录会被直接覆盖——
     * 覆盖后旧 afterSeq 会因为 turnId 不匹配被判为不可续读，这正是我们要的。
     */
    public Turn begin(String userId, String sessionId, int turnId) {
        long now = clock.getAsLong();
        String key = key(userId, sessionId);
        Slot slot = slots.computeIfAbsent(key, k -> new Slot(k, userId, sessionId));
        synchronized (slot) {
            slot.turnId = turnId;
            slot.seq = 0;
            slot.dropped = 0;
            slot.done = false;
            slot.endedAt = 0L;
            slot.lastTouch = now;
            slot.frames.clear();
        }
        if (mirror != null) {
            mirror.remove(userId, sessionId);
        }
        evictIfNeeded(now);
        return new Turn(slot, turnId);
    }

    /**
     * 记一帧并返回它的序号（从 1 开始）。
     *
     * <p>调用方必须已经写出该帧：先写后记，才保证「服务端记了」等价于「客户端有机会收到」。
     * 反过来会让客户端请求一个其实从没发出去的帧。
     */
    public int record(Turn turn, String event, String data) {
        if (turn == null) {
            return 0;
        }
        Slot slot = turn.slot;
        synchronized (slot) {
            // 轮次已经换了（用户打断了这轮又开了新的）：迟到的帧不该写进新一轮
            if (slot.turnId != turn.turnId) {
                return 0;
            }
            slot.lastTouch = clock.getAsLong();
            int seq = ++slot.seq;
            slot.frames.addLast(new Frame(seq, event, data));
            while (slot.frames.size() > MAX_FRAMES_PER_TURN) {
                slot.frames.removeFirst();
                slot.dropped++;
            }
            return seq;
        }
    }

    /** 标记这一轮结束；结束后仍保留 {@link #RETENTION_MS} 供续读 */
    public void finish(Turn turn) {
        if (turn == null) {
            return;
        }
        Slot slot = turn.slot;
        SseReplaySnapshot snapshot = null;
        synchronized (slot) {
            if (slot.turnId != turn.turnId) {
                return;
            }
            long now = clock.getAsLong();
            slot.done = true;
            slot.endedAt = now;
            slot.lastTouch = now;
            // 只在「完整一轮」时写镜像：容量淘汰过帧的话，快照里缺了开头，
            // 客户端拿 afterSeq=0 会以为接上的是全文。宁可不保存，让它重新拉全量。
            if (mirror != null && slot.dropped == 0) {
                snapshot = new SseReplaySnapshot();
                snapshot.setTurnId(slot.turnId);
                snapshot.setNextSeq(slot.seq);
                List<SseReplaySnapshot.FrameDto> dto = new ArrayList<>();
                for (Frame f : slot.frames) {
                    dto.add(new SseReplaySnapshot.FrameDto(f.seq(), f.event(), f.data()));
                }
                snapshot.setFrames(dto);
            }
        }
        if (snapshot != null) {
            mirror.save(slot.userId, slot.sessionId, snapshot);
        } else if (mirror != null) {
            mirror.remove(slot.userId, slot.sessionId);
        }
    }

    /**
     * 作废本轮：不是「正常结束」，而是「这轮的内容不该被续读」。
     *
     * <p>典型场景是生成失败后整个响应被 reset 成 503 JSON——客户端已经收到的半截 SSE
     * 和最终落库的内容不一致，此时补发半截会让用户看到一段"其实没说完、也没被保存"的话。
     * 清空后 {@link #replay} 会返回「已完成但没有任何帧」，客户端据此重新发起而不是拼接。
     */
    public void abandon(Turn turn) {
        if (turn == null) {
            return;
        }
        Slot slot = turn.slot;
        synchronized (slot) {
            if (slot.turnId != turn.turnId) {
                return;
            }
            long now = clock.getAsLong();
            slot.frames.clear();
            slot.done = true;
            slot.endedAt = now;
            slot.lastTouch = now;
        }
        // 半截 SSE 与最终落库内容不一致，镜像里若还留着上一轮的 DONE 也会误导客户端
        if (mirror != null) {
            mirror.remove(slot.userId, slot.sessionId);
        }
    }

    /**
     * 取 {@code afterSeq} 之后的帧。
     *
     * @param turnId   客户端上一轮记住的轮次；null 表示不校验（仅调试用）
     * @param afterSeq 客户端已收到的最大序号；0 表示从头
     */
    public Replay replay(String userId, String sessionId, Integer turnId, int afterSeq) {
        if (sessionId == null) {
            return new Replay(State.NONE, 0, 0, new ArrayList<>(), "缺少 sessionId");
        }
        String key = key(userId, sessionId);
        Slot slot = slots.get(key);
        if (slot == null) {
            // 本地没有记录：可能是实例重启、请求打到另一个实例、或缓存被淘汰。
            // 有外部镜像时从这里补发 DONE 快照；没有则维持原来的「不可续读」结论。
            return replayFromMirror(userId, sessionId, turnId, afterSeq);
        }
        long now = clock.getAsLong();
        synchronized (slot) {
            if (slot.done && now - slot.endedAt > RETENTION_MS) {
                slots.remove(key);
                return replayFromMirror(userId, sessionId, turnId, afterSeq);
            }
            if (turnId != null && turnId != slot.turnId) {
                // 跨轮续读会让客户端把两轮不同的回复拼成一段，比丢掉更糟
                return new Replay(State.NONE, slot.turnId, 0, new ArrayList<>(),
                        "轮次已变化（客户端 turnId=" + turnId + "，当前=" + slot.turnId + "）");
            }
            if (afterSeq < slot.dropped) {
                // 请求的位置早被容量淘汰：给部分帧会让客户端以为接上了
                return new Replay(State.NONE, slot.turnId, slot.seq, new ArrayList<>(),
                        "请求位置已被丢弃（已丢 " + slot.dropped + " 帧）");
            }
            List<Frame> out = new ArrayList<>();
            Iterator<Frame> it = slot.frames.iterator();
            while (it.hasNext()) {
                Frame f = it.next();
                if (f.seq > afterSeq) {
                    out.add(f);
                }
            }
            slot.lastTouch = now;
            return new Replay(slot.done ? State.DONE : State.LIVE, slot.turnId, slot.seq, out, null);
        }
    }

    /**
     * 从外部镜像补发 DONE 快照。
     * <p>
     * 三条校验一个都不能少：轮次必须匹配（否则会把两轮回复拼成一段）、
     * 快照必须完整（被容量淘汰过的轮次根本没写镜像）、请求位置不能落在缺口之前。
     * 镜像异常一律按「没有记录」处理，不能让补救手段把主流程拖垮。
     */
    private Replay replayFromMirror(String userId, String sessionId, Integer turnId, int afterSeq) {
        if (mirror == null) {
            return new Replay(State.NONE, 0, 0, new ArrayList<>(), "没有这轮的记录（可能已过期）");
        }
        SseReplaySnapshot snapshot;
        try {
            snapshot = mirror.load(userId, sessionId);
        } catch (Exception e) {
            snapshot = null;
        }
        if (snapshot == null) {
            return new Replay(State.NONE, 0, 0, new ArrayList<>(), "没有这轮的记录（可能已过期）");
        }
        if (turnId != null && turnId != snapshot.getTurnId()) {
            return new Replay(State.NONE, snapshot.getTurnId(), 0, new ArrayList<>(),
                    "轮次已变化（客户端 turnId=" + turnId + "，当前=" + snapshot.getTurnId() + "）");
        }
        List<SseReplaySnapshot.FrameDto> dto = snapshot.getFrames();
        List<Frame> frames = new ArrayList<>();
        int firstSeq = Integer.MAX_VALUE;
        for (SseReplaySnapshot.FrameDto d : dto) {
            frames.add(new Frame(d.getSeq(), d.getEvent(), d.getData()));
            firstSeq = Math.min(firstSeq, d.getSeq());
        }
        // 快照只保存完整轮次；若首帧不是 1，说明镜像里也缺了开头，不能给出部分内容
        if (!frames.isEmpty() && firstSeq > 1 && afterSeq < firstSeq - 1) {
            return new Replay(State.NONE, snapshot.getTurnId(), snapshot.getNextSeq(),
                    new ArrayList<>(), "请求位置已被丢弃（镜像首帧 seq=" + firstSeq + "）");
        }
        List<Frame> out = new ArrayList<>();
        for (Frame f : frames) {
            if (f.seq() > afterSeq) {
                out.add(f);
            }
        }
        return new Replay(State.DONE, snapshot.getTurnId(), snapshot.getNextSeq(), out, null);
    }

    /**
     * 缓冲键必须带 userId。sessionId 是前端生成的，两个用户撞上同一个字符串完全可能，
     * 而续读会把别人的半截回复发给另一个人。
     * 用 NUL 分隔，避免 ("ab","c") 与 ("a","bc") 拼成同一个键。
     */
    private static String key(String userId, String sessionId) {
        return (userId == null ? "" : userId) + '\u0000' + (sessionId == null ? "" : sessionId);
    }

    /** 会话数超限时淘汰：优先已结束且最久未访问的 */
    private void evictIfNeeded(long now) {
        if (slots.size() <= MAX_SESSIONS) {
            return;
        }
        slots.entrySet().removeIf(e -> {
            Slot s = e.getValue();
            synchronized (s) {
                return s.done && now - s.endedAt > RETENTION_MS;
            }
        });
        if (slots.size() <= MAX_SESSIONS) {
            return;
        }
        // 仍超限：按最近访问时间淘汰最旧的一条，宁可误伤也不能无限增长
        String oldestKey = null;
        long oldest = Long.MAX_VALUE;
        for (Map.Entry<String, Slot> e : slots.entrySet()) {
            long touch;
            synchronized (e.getValue()) {
                touch = e.getValue().lastTouch;
            }
            if (touch < oldest) {
                oldest = touch;
                oldestKey = e.getKey();
            }
        }
        if (oldestKey != null) {
            slots.remove(oldestKey);
        }
    }

    /** 仅供测试/运维观察 */
    int sessionCount() {
        return slots.size();
    }
}
