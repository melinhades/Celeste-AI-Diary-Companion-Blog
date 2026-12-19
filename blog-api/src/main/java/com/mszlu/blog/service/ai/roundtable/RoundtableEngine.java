package com.mszlu.blog.service.ai.roundtable;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.mszlu.blog.dao.mapper.MemoryMapper;
import com.mszlu.blog.dao.mapper.RoundtableSessionMapper;
import com.mszlu.blog.dao.pojo.Memory;
import com.mszlu.blog.dao.pojo.RoundtableSessionEntity;
import com.mszlu.blog.service.AgentTraceService;
import com.mszlu.blog.service.MemoryService;
import com.mszlu.blog.service.ai.AiClient;
import com.mszlu.blog.service.ai.AiMessage;
import com.mszlu.blog.service.ai.PromptBuilder;
import com.mszlu.blog.vo.ContextChunk;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 圆桌讨论引擎（demo 版）。
 *
 * 职责：按轮次驱动 5 个 AI 角色依次发言 → 接收人类插话 → 主持人开场/收尾 → 评审打分，
 * 全程通过 SSE 事件推给前端。单个角色的 AI 调用是非流式的（复用现有 AiClient），
 * 拿到完整发言后在服务端切片 + delta 事件做「逐字浮现」效果（伪流式）。
 *
 * 上下文策略：滑动窗口（最近 12 条发言）。后续可在此基础上叠加滚动摘要。
 */
@Component
@Slf4j
public class RoundtableEngine {

    @Autowired
    private AiClient aiClient;

    @Autowired
    private TurnScheduler turnScheduler;

    @Autowired
    private ConsensusTracker consensusTracker;

    @Autowired
    private MemoryService memoryService;

    @Autowired
    private MemoryMapper memoryMapper;

    @Autowired
    private RoundtableSessionMapper sessionMapper;

    @Autowired
    private AgentTraceService agentTraceService;

    @Autowired
    @Qualifier("aiExecutor")
    private Executor aiExecutor;

    /**
     * 每场会议各自的「旁路任务」状态。
     *
     * <p>引擎是单例 Bean，而一场会议可能同时有多个在跑。如果把这些状态挂在引擎实例上，
     * 两场会议就会互相抢闸门、甚至把 A 场的评分吃掉当成 B 场的结论。按 sessionId 分桶是必须的。
     */
    private static final class SessionPerfState {
        private final java.util.concurrent.atomic.AtomicBoolean summaryInFlight =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicBoolean judgeInFlight =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        private final java.util.concurrent.atomic.AtomicReference<Map<String, Object>> pendingScore =
                new java.util.concurrent.atomic.AtomicReference<>();
    }

    private final Map<String, SessionPerfState> perfStates = new java.util.concurrent.ConcurrentHashMap<>();

    private SessionPerfState perfState(RoundtableSession session) {
        return perfStates.computeIfAbsent(session.getId(), k -> new SessionPerfState());
    }

    /** 带入下一位发言者上下文的最近发言条数（滑动窗口） */
    private static final int CONTEXT_SPEECHES = 12;
    /** 单条发言伪流式切片字符数 */
    private static final int CHUNK_CHARS = 8;
    /** 切片推送间隔（毫秒），营造打字感 */
    private static final long CHUNK_INTERVAL_MS = 24L;
    /** owner 连接抖动后等待 SSE 自动重连的宽限期（毫秒），宽限内恢复则会议继续且事件补发 */
    private static final long OWNER_RECONNECT_GRACE_MS = 3000L;
    /** 每次间隙最多吐出的人类插话条数，防止刷屏 */
    private static final int MAX_INTERJECTIONS_PER_DRAIN = 3;
    /**
     * 连续生成失败（含熔断器打开后的快速失败）达到此值即提前收尾。
     * 不加这个上限的话，生成失败时 speechCount 不增长，while 条件永远成立——
     * 引擎会以限速允许的最快速度空转，每轮还广播一次 turn_prepare，前端被"准备发言"刷屏。
     */
    private static final int MAX_CONSECUTIVE_FAILURES = 3;
    /** 生成失败后的退避（毫秒），避免失败路径上继续硬打上游 */
    private static final long FAILURE_BACKOFF_MS = 1200L;
    /** 两条发言之间的最小间隔（毫秒），给前端演出留呼吸，也顺带压低上游请求密度 */
    private static final long SPEECH_INTERVAL_MS = 600L;
    /** 单条发言的输出上限（token）：提示词要求 60 字，留一倍余量防跑偏 */
    private static final int SPEECH_MAX_TOKENS = 220;
    /** 插话上限（token）：提示词要求 30 字 */
    private static final int INTERJECT_MAX_TOKENS = 120;

    /**
     * 每 N 条发言推送一次共识/分歧 pulse。
     * 每次 pulse 是一次完整的模型调用，原先每 2 条一次，把整体调用密度抬到贴着限额跑，
     * 是"一会儿疯狂输出、一会儿直接熔断"的主要诱因之一；放宽到 4 条，观感几乎无差。
     */
    private static final int PULSE_EVERY = 4;
    /** 第几条发言起开始触发评审（足够多轮后再评审，保证每人多次表达） */
    private static final int REVIEW_START = 20;
    /** 评审间隔 */
    private static final int REVIEW_EVERY = 8;
    /** 评审均分 ≥ 此阈值视为达成共识，自动收尾 */
    private static final int COMPLETE_AVG_THRESHOLD = 80;
    /** 硬上限发言条数（防烧 token） */
    private static final int MAX_SPEECHES = 120;
    /**
     * 整场会议的墙钟硬上限（毫秒）。
     *
     * <p>MAX_SPEECHES 管"最多跑多少条"，它管"最多跑多久"——两个维度不能互相替代：
     * 上游变慢时 120 条发言可以被拉到一小时以上，而每条间隔都在烧 token 和用户耐心。
     * 步数上限对此无能为力，因为它只数次数，不数时间。
     */
    private static final long MEETING_DEADLINE_MS = 20 * 60 * 1000L;
    /** 插话门控标记：候选角色对刚才的观点不反对时输出此标记，本轮不插话（等别人说完） */
    private static final String INTERJECT_PASS = "[PASS]";

    /**
     * 旁路任务（滚动摘要 / 异步评审）专用执行器，与 aiExecutor 物理隔离。
     *
     * <p>不能复用 aiExecutor：一场会议要占住一个线程跑完整场，而评审结果又是会议提前
     * 收尾的依据。两者共池时，并发会议数一旦达到核心线程数，池被会议线程占满、旁路任务
     * 全在队列里排队，会议拿不到评分，只能跑满 MAX_SPEECHES（120 条 × 600ms = 72s）
     * 甚至撞墙钟上限——「优化」反而把会议拖死。独立池 + CallerRunsPolicy：池饱和时任务
     * 退回会议线程同步执行，最多慢 1~2s，但绝不会出现「永远拿不到结果」。
     * 守护线程 + 秒级短任务，不随 Spring 生命周期关闭也不会阻塞 JVM 退出。</p>
     */
    private static final Executor SIDE_TASKS = new ThreadPoolExecutor(
            2, Math.max(4, Runtime.getRuntime().availableProcessors() * 2),
            60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "rt-side-");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy());

    /**
     * 每 N 条发言做一次插话判定。
     *
     * <p>插话判定是"为了一句可能不存在的反驳，先问一次模型"——实测九成返回 [PASS]，
     * 而它和正常发言是同样的模型、同样的延迟，等于把整场会议的调用量直接翻倍。
     * 每条都判会明显拉长会议总时长，隔一条判一次插话频率只是略降，节奏反而更干净
     * （不会出现连着两句都在插嘴）。</p>
     */
    private static final int INTERJECT_EVERY = 2;
    /** 滑动窗口外每新增 N 条未摘要发言，触发一次增量滚动摘要 */
    private static final int SUMMARY_EVERY = 6;
    /** 滚动摘要总体积上限，超过则整体再压缩 */
    private static final int SUMMARY_MAX_CHARS = 400;
    /** 评审均分低于此值触发主持人反思追问 */
    private static final int REFLECT_BELOW = 70;

    /** AI 特殊音效标记：[sfx:yolo] / [sfx:granny_haha]；容忍全角冒号/括号、大小写、落在句中 */
    private static final Pattern SFX_MARKER = Pattern.compile(
            "[\\[［]\\s*sfx\\s*[:：]\\s*([a-zA-Z_\\-]+)\\s*[\\]］]", Pattern.CASE_INSENSITIVE);
    /** 同一轮发言最多触发的特殊音效次数 */
    private static final int SFX_MAX_PER_TURN = 1;
    /** 同一角色两次特殊音效的最小间隔（毫秒），防刷屏 */
    private static final long SFX_COOLDOWN_MS = 30_000L;

    /** AI 表情标记：[emo:key]；key 必须是该角色立绘目录里存在的情绪，容错同 SFX */
    private static final Pattern EMO_MARKER = Pattern.compile(
            "[\\[［]\\s*emo\\s*[:：]\\s*([a-zA-Z_\\-]+)\\s*[\\]］]", Pattern.CASE_INSENSITIVE);
    /** 各角色可用表情，与 blog-ui/Atlases/Portraits/<角色>/ 的帧目录 1:1 */
    private static final Map<String, Set<String>> EMO_KEYS = Map.of(
            "madeline", Set.of("normal", "angry", "deadpan", "determined", "distracted",
                    "panic", "peaceful", "sad", "sadder", "surprised", "together", "upset"),
            "badeline", Set.of("normal", "angry", "angryAlt", "concerned", "freakA", "freakB",
                    "freakC", "sad", "scoff", "serious", "sigh", "upset", "worried", "worriedAlt", "yell"),
            "granny", Set.of("normal", "laugh", "mock"),
            "theo", Set.of("normal", "excited", "nailedit", "serious", "thinking", "worried", "wtf", "yolo"),
            "oshiro", Set.of("normal", "nervous", "worried", "serious", "sidehappy",
                    "sidesuspicious", "sideworried", "drama", "lostcontrol"));
    /** speakerId → (小写 key → 规范 key)，用于大小写容错 */
    private static final Map<String, Map<String, String>> EMO_LOOKUP = buildEmoLookup();

    private static Map<String, Map<String, String>> buildEmoLookup() {
        Map<String, Map<String, String>> out = new HashMap<>();
        EMO_KEYS.forEach((id, keys) -> {
            Map<String, String> m = new HashMap<>();
            for (String k : keys) m.put(k.toLowerCase(Locale.ROOT), k);
            out.put(id, m);
        });
        return out;
    }

    /** 六个评分维度，顺序即前端展示顺序 */
    private static final String[] SCORE_KEYS = {"conclusion", "evidence", "diversity", "focus", "interaction", "practical"};

    /** 在 aiExecutor 线程上跑完一整场会议 */
    public void run(RoundtableSession session) {
        aiExecutor.execute(() -> {
            // 幂等闸门：SSE 自动重连可能让同一场会议的 stream 被请求多次，
            // 但引擎只能有一个，否则整场讨论会重播。
            if (!session.tryStartEngine()) {
                log.info("圆桌会议引擎已在运行，忽略重复触发 sessionId={}", session.getId());
                return;
            }
            try {
                emitMeta(session);

                // 0. 知识库检索：议题主人相关记忆/日记 + Celeste 公共设定，供全场引用
                List<ContextChunk> refs = retrieveReferences(session);

                // 1. 主持人开场（流式：首字 0.4s 就能上屏，阻塞版要等整段写完）
                String open = streamHost(session, refs,
                        "会议刚开始。请用一两句话点题、说明讨论规则（每人简短发言，讨论会持续到众人形成共识为止，议题主人也可随时要求结束），并请 Madeline 先发言。称呼其他角色时一律用英文名。");
                if (open == null || open.trim().isEmpty()) {
                    // 流式失败时用阻塞版兜一次：开局不能没有主持人
                    String fallbackOpen = callHost(session, refs,
                            "会议刚开始。请用一两句话点题并请 Madeline 先发言。称呼用英文名。");
                    if (pushSpeech(session, RoundtablePersonas.HOST, "host", fallbackOpen)) return;
                }

                // 2. 自主调度循环：TurnScheduler 选下一位发言者，
                //    每 2 条发言推一次共识 pulse，第 12 条起每 6 条评审一次，达成共识自动收尾。
                Map<String, Object> finalScore = null;
                int speechCount = session.getSpeechCount();
                int round = 0;
                int consecutiveFailures = 0;
                long meetingStartedAt = System.currentTimeMillis();
                while (!session.isStopRequested() && session.isOwnerConnected() && speechCount < MAX_SPEECHES
                        && System.currentTimeMillis() - meetingStartedAt < MEETING_DEADLINE_MS) {
                    round++;

                    // 处理人类插话
                    List<String> userSaid = drainInterjections(session);
                    if (userSaid == null) return;
                    String forcedId = null;
                    String addressedQuestion = null;
                    for (String text : userSaid) {
                        RoundtablePersonas m = RoundtablePersonas.matchMention(text);
                        if (m != null) { forcedId = m.getId(); addressedQuestion = text; }
                    }

                    // 调度下一位发言者
                    TurnScheduler.ScheduleResult sched = turnScheduler.schedule(session, forcedId);
                    RoundtablePersonas target = RoundtablePersonas.byId(sched.getSpeakerId());
                    if (target == null) {
                        Thread.sleep(200);
                        speechCount = session.getSpeechCount();
                        continue;
                    }

                    if (broadcast(session, "turn_prepare", mapOf(
                            "speakerId", target.getId(), "action", sched.getAction(),
                            "publicNote", sched.getPublicNote()))) return;

                    String question = (forcedId != null && forcedId.equals(target.getId())) ? addressedQuestion : null;
                    String content = streamSpeaker(session, target, round, question, refs);
                    if (content == null || content.trim().isEmpty()) {
                        // 调度/生成过程属于内部事件，不在 transcript 展示（FR-8），静默跳过
                        consecutiveFailures++;
                        // 上游不可用（熔断打开时 chat 会立即返回 null）：连续失败到阈值就收尾，
                        // 不在这里空转——否则 speechCount 不增长，循环永远不会自己结束
                        if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                            log.warn("圆桌连续 {} 次生成失败，提前收尾 sessionId={}", consecutiveFailures, session.getId());
                            broadcast(session, "notice", mapOf(
                                    "text", "AI 服务暂时不可用，会议提前收尾"));
                            break;
                        }
                        Thread.sleep(FAILURE_BACKOFF_MS);
                        speechCount = session.getSpeechCount();
                        continue;
                    }
                    consecutiveFailures = 0;
                    speechCount = session.getSpeechCount();

                    // 自由插话：仅当某位角色强烈反对刚才的观点时才插一句，否则等别人说完。
                    // 判定按 INTERJECT_EVERY 抽稀——理由见该常量注释。
                    if (speechCount < MAX_SPEECHES - 1 && speechCount % INTERJECT_EVERY == 0) {
                        RoundtablePersonas interjector = pickInterjectionCandidate(session, target);
                        if (interjector != null) {
                            String inter = callInterjection(session, interjector, target, content.trim(), refs);
                            if (inter != null && !inter.trim().isEmpty()) {
                                if (pushSpeech(session, interjector, "ai", inter.trim())) return;
                                speechCount = session.getSpeechCount();
                            }
                        }
                    }

                    // 滚动摘要：旧发言掉出滑动窗口攒够一批就压一次，防止长会失忆
                    maybeUpdateSummary(session);

                    // pulse：每 PULSE_EVERY 条发言
                    if (speechCount % PULSE_EVERY == 0) {
                        Map<String, Object> pulse = consensusTracker.update(session);
                        if (broadcast(session, "pulse", pulse)) return;
                    }

                    // 评审：本轮**消费**上一轮异步评审的结果，再**发起**本轮评审。
                    // 为什么改成异步：judge 是 1-2s 的阻塞调用（要传最多 6000 字的逐字稿让模型打分），
                    // 插在发言循环里会把「下一位发言者」的登场硬生生推后 1-2 秒，
                    // 用户看到的就是圆桌每隔几条发言卡一下。评分对时序完全不敏感，晚一轮用上不影响结论。
                    SessionPerfState perf = perfState(session);
                    Map<String, Object> score = perf.pendingScore.getAndSet(null);
                    if (score != null && !Boolean.TRUE.equals(score.get("fallback"))) {
                        int avg = (int) score.get("avg");
                        if (avg >= COMPLETE_AVG_THRESHOLD) {
                            finalScore = score;
                            break;
                        }
                        // 自我反思：分数不达标时主持人当众点短板并追问，推着讨论补课
                        if (avg < REFLECT_BELOW) {
                            String weak = String.valueOf(score.get("weakest"));
                            String reflect = streamHost(session, refs,
                                    "刚结束的内部评审里，「" + dimLabel(weak) + "」这一项最弱（均分只有 " + avg + "）。"
                                    + "请用一两句话当众点出讨论在这个维度上的具体不足，并向最相关的人追问一句，"
                                    + "把讨论往实处推。这是中场追问，不是总结，不许收尾。称呼用英文名。");
                            if (reflect != null && !reflect.trim().isEmpty()) {
                                trace(session, "reflect", "avg=" + avg + " weakest=" + weak, reflect.trim(), 0);
                            }
                        }
                    }
                    if (speechCount >= REVIEW_START && (speechCount - REVIEW_START) % REVIEW_EVERY == 0
                            && perf.judgeInFlight.compareAndSet(false, true)) {
                        SIDE_TASKS.execute(() -> {
                            try {
                                Map<String, Object> s = judge(session);
                                if (s != null) {
                                    perf.pendingScore.set(s);
                                }
                            } catch (Exception e) {
                                log.warn("异步评审失败（不影响讨论） sessionId={}: {}", session.getId(), e.getMessage());
                            } finally {
                                perf.judgeInFlight.set(false);
                            }
                        });
                    }

                    // 轮次间隔：模型响应快时不留间隔会连着刷，观感像"疯狂输出"。
                    // 这个停顿同时压低了上游请求密度，是和限速互补的一层。
                    Thread.sleep(SPEECH_INTERVAL_MS);
                }
                session.setRounds(round);

                // 墙钟触发时必须告知：静默收尾会让用户以为讨论"自然结束"了，
                // 实际上是时间到了——这两种情况对议题的结论可信度完全不同。
                if (System.currentTimeMillis() - meetingStartedAt >= MEETING_DEADLINE_MS) {
                    log.warn("圆桌会议达到墙钟上限 {}ms，提前收尾 sessionId={}, rounds={}",
                            MEETING_DEADLINE_MS, session.getId(), round);
                    broadcast(session, "notice", mapOf("text", "这场聊得有点久了，我先按目前讨论到的收个尾"));
                }

                drainInterjections(session);

                String closing = streamHost(session, refs,
                        "讨论结束。请用口语化的一小段做总结：共识是什么、主要分歧是什么、给用户的可行建议是什么。不要分点、不要 JSON。");
                if (closing == null || closing.trim().isEmpty()) {
                    String fallbackClosing = callHost(session, refs,
                            "讨论结束。用一小段话总结共识、分歧与建议。不要分点、不要 JSON。");
                    if (fallbackClosing != null && !fallbackClosing.trim().isEmpty()) {
                        if (pushSpeech(session, RoundtablePersonas.HOST, "host", fallbackClosing.trim())) return;
                    }
                }

                if (finalScore == null) {
                    // 先收异步评审可能已经算完但还没被消费的那一份，省一次 1-2s 的同步打分
                    finalScore = perfState(session).pendingScore.getAndSet(null);
                }
                if (finalScore == null) {
                    // 评审过程是内部事件，不向前端广播 notice（FR-8）
                    finalScore = judge(session);
                }
                session.setScore(finalScore);
                broadcast(session, "score", finalScore);

                session.setStatus(session.isStopRequested() ? "ABORTED" : "FINISHED");
                Map<String, Object> done = new LinkedHashMap<>();
                done.put("sessionId", session.getId());
                done.put("topic", session.getTopic());
                done.put("status", session.getStatus());
                done.put("rounds", round);
                done.put("transcript", session.getTranscript());
                done.put("score", finalScore);
                broadcast(session, "done", done);

                // 散会收尾：落库 + 记忆沉淀（失败不影响已播完的会议）
                persistSession(session);
                extractMemories(session);
            } catch (Exception e) {
                log.warn("圆桌会议异常 sessionId={}, userId={}", session.getId(), session.getUserId(), e);
                broadcast(session, "error", mapOf("text", "会议中断：" + e.getMessage()));
                persistSession(session);
            } finally {
                // 旁路状态按 session 分桶，会议结束必须摘掉，否则引擎单例会一直攒着历史会议的对象
                perfStates.remove(session.getId());
            }
        });
    }

    // ==================== 发言调用 ====================

    /** 发言提示词：只有流式版在用（阻塞版 callSpeaker 已随流式改造删除），避免两套口径漂移 */
    private List<AiMessage> buildSpeakerMessages(RoundtableSession session, RoundtablePersonas p, int round,
                                                 String addressedQuestion, List<ContextChunk> refs) {
        List<AiMessage> msgs = new ArrayList<>();
        msgs.add(new AiMessage("system", p.systemPrompt()));

        StringBuilder user = new StringBuilder();
        user.append("议题：").append(session.getTopic()).append("\n");
        user.append("这是第 ").append(round).append(" 轮发言（讨论会持续到达成共识为止）。\n");
        String refBlock = referenceBlock(refs);
        if (!refBlock.isEmpty()) user.append(refBlock).append("\n");
        String record = recentRecord(session);
        if (addressedQuestion != null) {
            // 点名插队：最后一条就是人类的问题，要求直接回应
            user.append("目前为止的讨论记录：\n").append(record).append("\n");
            user.append("注意：人类用户刚刚点名叫你（").append(p.getEnName()).append("）发言，原话是：「")
                .append(addressedQuestion).append("」\n");
            user.append("你必须直接回答 TA 的问题或回应 TA 的观点，不许回避、不许转给别人。直接说内容：\n");
        } else if (record.isEmpty()) {
            user.append("目前还没有人发言，你是第一个，请直接针对议题亮明你的态度和理由。\n");
        } else {
            user.append("目前为止的讨论记录：\n").append(record).append("\n");
            user.append("现在轮到你（").append(p.getEnName())
                .append("）发言。请围绕议题给出新的推进：没人提过的角度、具体理由、反例、可执行建议，" +
                        "或推动大家走向结论。只讲一个你认为最关键的点，不许罗列两三条建议；" +
                        "如果你不同意前面某位的观点，直接点名 TA（用英文名）反驳；想追问谁就向 TA 提问；" +
                        "直接开口说你的内容，不要先总结别人说过什么，严禁复述原话。" +
                        "1~2 句话、不超过 60 个字，直接说：\n");
        }
        msgs.add(new AiMessage("user", user.toString()));
        return msgs;
    }

    /**
     * 流式发言：turn_start 立刻下发，文本随模型生成逐段推进，不再等整段生成完再装打字机。
     * <p>
     * 难点是 [emo:xxx] / [sfx:xxx] 标记可能出现在句子里，不能边流边发原文。
     * 这里保留 32 字符回退窗口：窗口内的内容暂不下发，确保任何标记在完整闭合后才被处理；
     * 标记剥离后表情/音效事件立即单独下发，前端据此换立绘，正文里不会漏出方括号。
     *
     * @return 已经下发给前端的干净正文；生成失败返回 null
     */
    private String streamSpeaker(RoundtableSession session, RoundtablePersonas p, int round,
                                 String addressedQuestion, List<ContextChunk> refs) throws InterruptedException {
        List<AiMessage> msgs = buildSpeakerMessages(session, p, round, addressedQuestion, refs);
        long ts = System.currentTimeMillis();
        if (sendEvent(session, "turn_start", mapOf(
                "speakerId", p.getId(), "role", "ai", "name", p.getEnName(),
                "color", p.getColor(), "ts", ts))) {
            return null;
        }
        Emitter e = new Emitter(session, p, ts);
        try {
            aiClient.streamChat(msgs, e::accept, session.getUserId());
        } catch (RuntimeException ex) {
            log.warn("圆桌流式发言失败 speaker={} sessionId={}: {}", p.getId(), session.getId(), ex.getMessage());
        }
        e.flush();
        if (e.emitted.length() == 0) {
            return null;
        }
        session.addSpeech(p.getId(), p.getEnName(), p.getColor(), "ai", e.emitted.toString());
        sendEvent(session, "turn_end", mapOf("speakerId", p.getId(), "ts", ts));
        return e.emitted.toString();
    }

    /** 流式发言的标记安全发射器：回退窗口 + 标记剥离 + 增量下发 */
    private final class Emitter {

        private static final int HOLDBACK = 32;

        private final RoundtableSession session;
        private final RoundtablePersonas persona;
        private final long ts;
        private final StringBuilder pending = new StringBuilder();
        private final StringBuilder emitted = new StringBuilder();
        private final String[] emo = new String[1];
        private final String[] sfx = new String[1];
        private boolean emoSent;
        private boolean sfxSent;
        /** 客户端断开或线程被中断：后续帧一律不再写 */
        private boolean stopped;

        private Emitter(RoundtableSession session, RoundtablePersonas persona, long ts) {
            this.session = session;
            this.persona = persona;
            this.ts = ts;
        }

        private void accept(String delta) {
            if (stopped || delta == null || delta.isEmpty()) return;
            pending.append(delta);
            drain(false);
        }

        private void flush() {
            drain(true);
        }

        /** 发一帧；中断异常在这里收敛成 stopped（Consumer 回调不允许抛受检异常） */
        private void emit(String event, Map<String, Object> payload) {
            if (stopped) return;
            try {
                if (sendEvent(session, event, payload)) stopped = true;
            } catch (InterruptedException e) {
                stopped = true;
                Thread.currentThread().interrupt();
            }
        }

        private void drain(boolean tail) {
            if (stopped) return;
            int safe = tail ? pending.length() : pending.length() - HOLDBACK;
            if (safe <= 0) return;
            String chunk = pending.substring(0, safe);
            pending.delete(0, safe);

            // 标记可能落在块内：先剥离再下发，正文里绝不出现 [emo:xxx]
            String noEmo = stripEmoMarkers(chunk, persona.getId(), emo);
            String clean = stripSfxMarkers(noEmo, sfx);
            if (!emoSent && emo[0] != null) {
                emoSent = true;
                emit("emo", mapOf("speakerId", persona.getId(), "kind", emo[0], "ts", ts));
            }
            if (!sfxSent && sfx[0] != null && allowSfx(session, persona.getId(), ts)) {
                sfxSent = true;
                emit("sfx", mapOf("speakerId", persona.getId(), "kind", sfx[0], "ts", ts));
            }
            if (clean.isEmpty()) return;
            emitted.append(clean);
            emit("delta", mapOf("speakerId", persona.getId(), "text", clean));
        }
    }

    /**
     * 自由插话（反对态度门控）：候选角色听完上一位发言后，只有强烈反对才插一句反驳。
     * 不反对 / 只想补充或追问时输出 [PASS]，本轮不插话。返回 null 表示跳过。
     */
    private String callInterjection(RoundtableSession session, RoundtablePersonas interjector,
                                    RoundtablePersonas lastSpeaker, String lastContent, List<ContextChunk> refs) {
        try {
            List<AiMessage> msgs = new ArrayList<>();
            msgs.add(new AiMessage("system", interjector.systemPrompt()));
            StringBuilder user = new StringBuilder();
            user.append("议题：").append(session.getTopic()).append("\n");
            String refBlock = referenceBlock(refs);
            if (!refBlock.isEmpty()) user.append(refBlock).append("\n");
            user.append("刚刚 ").append(lastSpeaker.getEnName()).append(" 说：「").append(lastContent).append("」\n");
            user.append("自由讨论阶段。只有当你【强烈反对】他刚才的观点时才插话：\n");
            user.append("- 直接点名反驳（用英文名），一句、不超过 30 个字，必须针对他说的这个观点本身，说明你为什么不同意；\n");
            user.append("- 不许自说自话另起话题，不许顺着补充，不许重复任何人说过的观点。\n");
            user.append("如果你不反对，或者只是想补充、追问、表示赞同，什么都别说，只回复 ").append(INTERJECT_PASS).append("。");
            msgs.add(new AiMessage("user", user.toString()));
            String out = aiClient.chatQuick(msgs, false, aiClient.fastModelOrMain(),
                    session.getUserId(), INTERJECT_MAX_TOKENS);
            if (out == null) return null;
            String trimmed = out.trim();
            // 门控：不反对就跳过本次插话
            if (trimmed.isEmpty() || trimmed.contains(INTERJECT_PASS)) {
                trace(session, "interject", "speaker=" + lastSpeaker.getId(), interjector.getId() + " pass", 0);
                return null;
            }
            return trimmed;
        } catch (Exception e) {
            log.warn("插话生成失败（跳过本次插话）: {}", e.getMessage());
            return null;
        }
    }

    /** 调主持人（阻塞版）：只留作没有说话流可用的兜底 */
    private String callHost(RoundtableSession session, List<ContextChunk> refs, String instruction) {
        return aiClient.chatQuick(hostMessages(session, refs, instruction), false,
                aiClient.fastModelOrMain(), session.getUserId());
    }

    /** 主持人消息装配：阻塞版与流式版共用一套口径，避免两条路写法漂移 */
    private List<AiMessage> hostMessages(RoundtableSession session, List<ContextChunk> refs,
                                         String instruction) {
        List<AiMessage> msgs = new ArrayList<>();
        msgs.add(new AiMessage("system", RoundtablePersonas.hostPrompt(session.getTopic())));
        StringBuilder user = new StringBuilder();
        String refBlock = referenceBlock(refs);
        if (!refBlock.isEmpty()) user.append(refBlock).append("\n\n");
        String record = recentRecord(session);
        if (!record.isEmpty()) {
            user.append("讨论记录：\n").append(record).append("\n\n");
        }
        user.append(instruction);
        msgs.add(new AiMessage("user", user.toString()));
        return msgs;
    }

    /**
     * 主持人发言的流式版：开场 / 中场追问 / 收尾。
     *
     * <p>为什么值得单独一条路：开场是整场会议的第一印象。阻塞版要等模型把整段话写完
     * 才一次性推下去（实测 1.83s），这期间前端是纯空白；改成流式后首字 0.41s 就到，
     * 剩下的字边生成边播，观感从「卡住」变成「主持人正在说话」。
     * 追问与收尾同样是短文本，流式没有任何副作用。
     */
    private String streamHost(RoundtableSession session, List<ContextChunk> refs, String instruction)
            throws InterruptedException {
        RoundtablePersonas p = RoundtablePersonas.HOST;
        List<AiMessage> msgs = hostMessages(session, refs, instruction);
        long ts = System.currentTimeMillis();
        if (sendEvent(session, "turn_start", mapOf(
                "speakerId", p.getId(), "role", "host", "name", p.getEnName(),
                "color", p.getColor(), "ts", ts))) {
            return null;
        }
        Emitter e = new Emitter(session, p, ts);
        try {
            aiClient.streamChat(msgs, e::accept, session.getUserId());
        } catch (RuntimeException ex) {
            log.warn("圆桌主持流式发言失败 sessionId={}: {}", session.getId(), ex.getMessage());
        }
        e.flush();
        if (e.emitted.length() == 0) {
            return null;
        }
        session.addSpeech(p.getId(), p.getEnName(), p.getColor(), "host", e.emitted.toString());
        sendEvent(session, "turn_end", mapOf("speakerId", p.getId(), "ts", ts));
        return e.emitted.toString();
    }

    // ==================== 知识库检索 ====================

    /** 会议开场时按议题做一次 RAG 检索（记忆 + 日记分片 + Celeste 设定），失败静默降级为空 */
    private List<ContextChunk> retrieveReferences(RoundtableSession session) {
        long t0 = System.currentTimeMillis();
        try {
            List<ContextChunk> refs = memoryService.searchContext(session.getUserId(), session.getTopic(), 6);
            refs = refs == null ? new ArrayList<>() : refs;
            StringBuilder labels = new StringBuilder();
            for (ContextChunk c : refs) labels.append("[").append(c.sourceLabel()).append("]");
            trace(session, "retrieve", "query=" + session.getTopic(),
                    refs.size() + "条 " + labels, System.currentTimeMillis() - t0);
            session.setPublicContextSafe(refs.stream().allMatch(c -> "lore".equals(c.getSource())));
            return refs;
        } catch (Exception e) {
            log.warn("圆桌知识库检索失败，跳过背景资料 sessionId={}: {}", session.getId(), e.getMessage());
            trace(session, "retrieve", "query=" + session.getTopic(), "error: " + e.getMessage(),
                    System.currentTimeMillis() - t0);
            return new ArrayList<>();
        }
    }

    /** 把检索结果压成 prompt 里的背景资料块；无结果返回空串 */
    private String referenceBlock(List<ContextChunk> refs) {
        if (refs == null || refs.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("【背景资料】以下是从议题主人的记忆、日记和 Celeste 设定中检索到的相关真实素材，" +
                "引用时可以据此论证，但别逐字照搬、别报出处文件名；与议题无关的部分直接忽略：\n");
        for (ContextChunk c : refs) {
            sb.append("- [").append(c.sourceLabel()).append("] ").append(c.getText()).append("\n");
        }
        return sb.toString();
    }

    // ==================== 插话调度 ====================

    /**
     * 选出本次插话的候选人（发言次数最少的非上一发言人，保证均衡）。
     * 是否真的插话由 callInterjection 的反对态度门控决定——不反对就等别人说完。
     */
    private RoundtablePersonas pickInterjectionCandidate(RoundtableSession session, RoundtablePersonas last) {
        Map<String, Integer> counts = new HashMap<>();
        for (RoundtablePersonas p : RoundtablePersonas.aiSpeakers()) counts.put(p.getId(), 0);
        for (Map<String, Object> m : session.getTranscript()) {
            String rid = (String) m.get("speakerId");
            if (counts.containsKey(rid)) counts.put(rid, counts.get(rid) + 1);
        }
        RoundtablePersonas best = null;
        int bestCount = Integer.MAX_VALUE;
        for (RoundtablePersonas p : RoundtablePersonas.aiSpeakers()) {
            if (p.getId().equals(last.getId())) continue;
            int c = counts.get(p.getId());
            if (c < bestCount) { bestCount = c; best = p; }
        }
        return best;
    }

    /** 滑动窗口：最近 N 条发言，压成纯文本；人类发言特殊标注，让 AI 识别其权重 */
    private String recentRecord(RoundtableSession session) {
        List<Map<String, Object>> all = session.getTranscript();
        int from = Math.max(0, all.size() - CONTEXT_SPEECHES);
        StringBuilder sb = new StringBuilder();
        String summary = session.getRollingSummary();
        if (!summary.isEmpty() && from > 0) {
            sb.append("（此前讨论的滚动摘要）\n").append(summary).append("\n\n");
        }
        for (int i = from; i < all.size(); i++) {
            Map<String, Object> m = all.get(i);
            if ("user".equals(m.get("role"))) {
                sb.append("【你（议题主人·人类）】").append(m.get("content")).append("\n");
            } else {
                sb.append("【").append(m.get("name")).append("】").append(m.get("content")).append("\n");
            }
        }
        return sb.toString().trim();
    }

    // ==================== 滚动摘要 ====================

    /**
     * 旧发言掉出滑动窗口攒够 SUMMARY_EVERY 条就压一次增量摘要。
     * 只在 engine 线程调用（每轮一次），LLM 失败静默跳过，不影响发言。
     */
    private void maybeUpdateSummary(RoundtableSession session) {
        List<Map<String, Object>> all = session.getTranscript();
        int overflow = all.size() - CONTEXT_SPEECHES;
        if (overflow <= 0) return;
        if (overflow - session.getSummarizedUpTo() < SUMMARY_EVERY) return;
        // 旁路异步：摘要只在 recentRecord() 里被读，晚一轮用上没有语义损失，
        // 但同步跑会把「下一位发言者」的登场硬生生推迟 1-2 秒，用户看到的就是圆桌卡了一下。
        // 用 CAS 闸门防止上一条还没跑完又提交一条（两次并发写 rollingSummary 会互相覆盖）。
        if (!perfState(session).summaryInFlight.compareAndSet(false, true)) return;
        SIDE_TASKS.execute(() -> {
            try {
                summarizeOverflow(session, all, overflow);
            } catch (Exception e) {
                log.warn("滚动摘要失败（不影响讨论） sessionId={}: {}", session.getId(), e.getMessage());
            } finally {
                perfState(session).summaryInFlight.set(false);
            }
        });
    }

    /** 滚动摘要的实际工作，已移到 aiExecutor 上执行；异常由调用方兜住 */
    private void summarizeOverflow(RoundtableSession session, List<Map<String, Object>> all, int overflow) {
        long t0 = System.currentTimeMillis();
        try {
            StringBuilder older = new StringBuilder();
            for (int i = session.getSummarizedUpTo(); i < overflow; i++) {
                Map<String, Object> m = all.get(i);
                older.append("【").append(m.get("name")).append("】").append(m.get("content")).append("\n");
            }
            String raw = aiClient.chatQuick(Collections.singletonList(new AiMessage("user",
                    PromptBuilder.roundtableSummaryPrompt(session.getTopic(), older.toString()))),
                    false, aiClient.fastModelOrMain(), session.getUserId());
            if (raw != null && !raw.trim().isEmpty()) {
                String fresh = raw.trim();
                String prev = session.getRollingSummary();
                String merged = prev.isEmpty() ? fresh : prev + "\n" + fresh;
                if (merged.length() > SUMMARY_MAX_CHARS) {
                    String re = aiClient.chatQuick(Collections.singletonList(new AiMessage("user",
                            "把下面的圆桌讨论摘要整体压缩到 " + SUMMARY_MAX_CHARS + " 字以内，"
                                    + "优先保留未解决的分歧、关键决定和用户的实际处境，只输出压缩结果：\n" + merged)),
                            false, aiClient.fastModelOrMain(), session.getUserId());
                    merged = (re != null && !re.trim().isEmpty()) ? re.trim()
                            : merged.substring(merged.length() - SUMMARY_MAX_CHARS);
                }
                session.setRollingSummary(merged);
                session.setSummarizedUpTo(overflow);
                trace(session, "summary", older.toString(), merged, System.currentTimeMillis() - t0);
            }
        } catch (Exception e) {
            log.warn("圆桌滚动摘要失败（跳过）: {}", e.getMessage());
        }
    }

    // ==================== 落库与记忆沉淀 ====================

    /** 会议结束（含异常中断）整体落库；幂等：已存在则更新 */
    private void persistSession(RoundtableSession session) {
        try {
            if (sessionMapper.selectById(session.getId()) != null) return; // 正常路径只落一次
            RoundtableSessionEntity e = new RoundtableSessionEntity();
            e.setId(session.getId());
            e.setUserId(session.getUserId());
            e.setTopic(session.getTopic());
            e.setStatus(session.getStatus());
            e.setRounds(session.getRounds());
            e.setSpeechCount(session.getSpeechCount());
            e.setScore(session.getScore() == null ? null : JSON.toJSONString(session.getScore()));
            e.setTranscript(JSON.toJSONString(session.getTranscript()));
            e.setCreateDate(session.getCreatedAt());
            e.setFinishDate(System.currentTimeMillis());
            sessionMapper.insert(e);
            trace(session, "persist",
                    "topic=" + session.getTopic() + " speeches=" + session.getSpeechCount(),
                    session.getStatus(), 0);
        } catch (Exception ex) {
            log.warn("圆桌会议落库失败 sessionId={}: {}", session.getId(), ex.getMessage());
        }
    }

    /** 散会后把"用户自己的处境/决定/打算"提取成记忆条目（带向量），下次任何对话可 RAG 命中 */
    private void extractMemories(RoundtableSession session) {
        long t0 = System.currentTimeMillis();
        try {
            List<Map<String, Object>> all = session.getTranscript();
            if (all.size() < 6 || session.getUserId() == null) return;
            String digest = transcriptDigest(session, 3500);
            String raw = aiClient.chatQuick(Collections.singletonList(new AiMessage("user",
                    PromptBuilder.roundtableMemoryPrompt(session.getTopic(), digest))),
                    true, aiClient.fastModelOrMain(), session.getUserId());
            if (raw == null) return;
            JSONArray arr = JSON.parseObject(raw).getJSONArray("memories");
            if (arr == null || arr.isEmpty()) return;
            int saved = 0;
            for (int i = 0; i < arr.size() && saved < 3; i++) {
                JSONObject m = arr.getJSONObject(i);
                String content = m == null ? null : m.getString("content");
                if (content == null || content.trim().isEmpty()) continue;
                content = content.trim();
                Memory mem = new Memory();
                mem.setUserId(session.getUserId());
                mem.setContent(content);
                mem.setType("event");
                mem.setStatus("open");
                Integer imp = m.getInteger("importance");
                mem.setImportance(imp == null ? 6 : Math.max(1, Math.min(10, imp)));
                mem.setCreateDate(System.currentTimeMillis());
                float[] vec = aiClient.embed(content, session.getUserId());
                if (vec != null) mem.setEmbedding(JSON.toJSONString(vec));
                memoryMapper.insert(mem);
                saved++;
            }
            trace(session, "memory_extract", digest, "saved=" + saved, System.currentTimeMillis() - t0);
        } catch (Exception e) {
            log.warn("圆桌记忆提取失败 sessionId={}: {}", session.getId(), e.getMessage());
        }
    }

    // ==================== 追踪与辅助 ====================

    private void trace(RoundtableSession session, String event, String input, String output, long latencyMs) {
        agentTraceService.record("roundtable", session.getId(), session.getUserId(),
                event, input, output, latencyMs);
    }

    /** 全量逐字稿压成纯文本，超长取尾部（结论集中在末尾） */
    private String transcriptDigest(RoundtableSession session, int maxChars) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> m : session.getTranscript()) {
            sb.append("【").append(m.get("name")).append("】").append(m.get("content")).append("\n");
        }
        String s = sb.toString();
        return s.length() <= maxChars ? s : s.substring(s.length() - maxChars);
    }

    private static final Map<String, String> DIM_LABELS = Map.of(
            "conclusion", "结论达成度", "evidence", "论证充分度", "diversity", "视角多样性",
            "focus", "聚焦度", "interaction", "互动性", "practical", "实用性");

    private String dimLabel(String key) {
        return DIM_LABELS.getOrDefault(key, key);
    }

    // ==================== 评审 ====================

    private Map<String, Object> judge(RoundtableSession session) {
        Map<String, Object> fallback = fallbackScore("评审服务暂时不可用，以下为占位评分。");
        StringBuilder record = new StringBuilder();
        for (Map<String, Object> m : session.getTranscript()) {
            record.append("【").append(m.get("name")).append("】").append(m.get("content")).append("\n");
        }
        if (record.length() > 6000) {
            record.setLength(6000);
        }
        long t0 = System.currentTimeMillis();
        String raw = aiClient.chatQuick(java.util.Collections.singletonList(
                new AiMessage("user", PromptBuilder.roundtableJudgePrompt(session.getTopic(), record.toString()))),
                true, aiClient.fastModelOrMain(), session.getUserId());
        if (raw == null) return fallback;
        try {
            JSONObject json = JSON.parseObject(raw);
            JSONObject scores = json.getJSONObject("scores");
            Map<String, Integer> scoreMap = new LinkedHashMap<>();
            int sum = 0;
            for (String key : SCORE_KEYS) {
                int v = clamp(scores == null ? null : scores.getInteger(key), 0, 100);
                scoreMap.put(key, v);
                sum += v;
            }
            int avg = Math.round(sum / (float) SCORE_KEYS.length);
            List<String> todos = new ArrayList<>();
            JSONArray arr = json.getJSONArray("todos");
            if (arr != null) {
                for (int i = 0; i < arr.size() && todos.size() < 4; i++) {
                    String t = arr.getString(i);
                    if (t != null && !t.trim().isEmpty()) todos.add(t.trim());
                }
            }
            String comment = json.getString("comment");
            if (comment == null || comment.trim().isEmpty()) comment = "（评审未给出综评）";

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("scores", scoreMap);
            out.put("avg", avg);
            out.put("grade", gradeOf(avg));
            out.put("weakest", weakestOf(scoreMap));
            out.put("comment", comment.trim());
            out.put("todos", todos);
            trace(session, "judge", "transcript=" + session.getSpeechCount() + "条",
                    "avg=" + avg + " weakest=" + out.get("weakest") + " " + comment.trim(),
                    System.currentTimeMillis() - t0);
            return out;
        } catch (Exception e) {
            log.warn("圆桌评审 JSON 解析失败，使用占位评分: {}", e.getMessage());
            return fallback;
        }
    }

    /** 六个维度里得分最低的那个（反思追问的靶子） */
    private String weakestOf(Map<String, Integer> scoreMap) {
        String weak = SCORE_KEYS[0];
        int min = Integer.MAX_VALUE;
        for (String k : SCORE_KEYS) {
            int v = scoreMap.getOrDefault(k, 0);
            if (v < min) { min = v; weak = k; }
        }
        return weak;
    }

    /** AI 评审不可用时的兜底：保证评级卡片永远能渲染 */
    private Map<String, Object> fallbackScore(String comment) {
        Map<String, Integer> scoreMap = new LinkedHashMap<>();
        int sum = 0;
        for (String key : SCORE_KEYS) {
            scoreMap.put(key, 75);
            sum += 75;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scores", scoreMap);
        out.put("avg", 75);
        out.put("grade", "B");
        out.put("comment", comment);
        out.put("todos", new ArrayList<String>());
        out.put("fallback", true);
        return out;
    }

    private String gradeOf(int avg) {
        if (avg >= 90) return "S";
        if (avg >= 80) return "A";
        if (avg >= 70) return "B";
        return "C";
    }

    private int clamp(Integer v, int min, int max) {
        if (v == null) return 70;
        return Math.max(min, Math.min(max, v));
    }

    // ==================== SSE 推送 ====================

    /**
     * 实时发言事件的统一出口：广播失败（owner 连接刚断）时先给一个重连宽限期，
     * 宽限内连接恢复则把该事件补发给新订阅者并继续会议；宽限后仍断线才终止。
     * 这样网络瞬断 / EventSource 自动重连既不会重播整场，也不会丢失当前发言。
     */
    private boolean sendEvent(RoundtableSession session, String eventName, Object payload)
            throws InterruptedException {
        if (broadcast(session, eventName, payload)) {
            Thread.sleep(OWNER_RECONNECT_GRACE_MS);
            if (!session.isOwnerConnected()) return true;
            broadcast(session, eventName, payload);   // 重连已恢复：向新 emitter 补发
        }
        return false;
    }

    /** 一条发言：turn_start →（可选特殊音效 →）若干 delta（伪流式逐字）→ turn_end，同时入逐字稿 */
    private boolean pushSpeech(RoundtableSession session,
                               RoundtablePersonas persona, String role, String content) throws InterruptedException {
        // 先抠出 [emo:...] / [sfx:...] 标记：正文/逐字稿只保留干净文本，事件单独下发
        String[] emoKind = new String[1];
        content = stripEmoMarkers(content, persona.getId(), emoKind);
        String[] sfxKind = new String[1];
        content = stripSfxMarkers(content, sfxKind);
        long ts = System.currentTimeMillis();
        if (sendEvent(session, "turn_start", mapOf(
                "speakerId", persona.getId(), "role", role, "name", persona.getEnName(),
                "color", persona.getColor(), "ts", ts))) return true;

        // 模型显式指定的表情优先于前端关键词推断
        if (emoKind[0] != null) {
            if (sendEvent(session, "emo", mapOf(
                    "speakerId", persona.getId(), "kind", emoKind[0], "ts", ts))) return true;
        }

        // 冷却闸门在服务端：同一角色冷却内静默丢弃，不播也不下发
        if (sfxKind[0] != null && allowSfx(session, persona.getId(), ts)) {
            if (sendEvent(session, "sfx", mapOf(
                    "speakerId", persona.getId(), "kind", sfxKind[0], "ts", ts))) return true;
        }

        int len = content.length();
        for (int i = 0; i < len; i += CHUNK_CHARS) {
            int end = Math.min(i + CHUNK_CHARS, len);
            if (sendEvent(session, "delta", mapOf("speakerId", persona.getId(), "text", content.substring(i, end))))
                return true;
            Thread.sleep(CHUNK_INTERVAL_MS);
        }

        session.addSpeech(persona.getId(), persona.getEnName(), persona.getColor(), role, content);
        return sendEvent(session, "turn_end", mapOf("speakerId", persona.getId(), "ts", ts));
    }

    /**
     * 抠出内容里的 [sfx:xxx] 标记并从正文删除，只取第一个可识别标记。
     * 容错：全角冒号“：”/全角括号［］、任意大小写、标记落在句中等；未识别的 sfx 标记也一律剥离，
     * 避免漏显成正文。
     */
    private static String stripSfxMarkers(String content, String[] outKind) {
        if (content == null) return "";
        Matcher m = SFX_MARKER.matcher(content);
        StringBuilder sb = new StringBuilder(content.length());
        int last = 0;
        int accepted = 0;
        while (m.find()) {
            sb.append(content, last, m.start());
            if (accepted < SFX_MAX_PER_TURN) {
                String kind = normalizeSfxKind(m.group(1));
                if (kind != null) {
                    outKind[0] = kind;
                    accepted++;
                }
            }
            last = m.end();
        }
        sb.append(content, last, content.length());
        return sb.toString().trim();
    }

    /** 标记别名归一：yolo / theo_yolo → yolo；granny_haha / haha / laugh / granny_laugh → granny_haha */
    private static String normalizeSfxKind(String raw) {
        String k = raw == null ? "" : raw.toLowerCase(Locale.ROOT);
        if ("yolo".equals(k) || "theo_yolo".equals(k)) return "yolo";
        if ("granny_haha".equals(k) || "haha".equals(k) || "laugh".equals(k) || "granny_laugh".equals(k))
            return "granny_haha";
        return null;
    }

    /**
     * 抠出 [emo:xxx] 标记并从正文删除；只取第一个该角色合法的表情，其余（含未知 key）一律剥离。
     */
    private static String stripEmoMarkers(String content, String speakerId, String[] outEmo) {
        if (content == null) return "";
        Matcher m = EMO_MARKER.matcher(content);
        StringBuilder sb = new StringBuilder(content.length());
        int last = 0;
        boolean accepted = false;
        while (m.find()) {
            sb.append(content, last, m.start());
            if (!accepted) {
                String key = normalizeEmoKind(speakerId, m.group(1));
                if (key != null) {
                    outEmo[0] = key;
                    accepted = true;
                }
            }
            last = m.end();
        }
        sb.append(content, last, content.length());
        return sb.toString().trim();
    }

    /** 表情 key 归一：忽略大小写，且必须是该角色立绘里存在的情绪 */
    private static String normalizeEmoKind(String speakerId, String raw) {
        if (raw == null || speakerId == null) return null;
        Map<String, String> lookup = EMO_LOOKUP.get(speakerId);
        if (lookup == null) return null;
        return lookup.get(raw.toLowerCase(Locale.ROOT));
    }

    /** 冷却闸门：同角色冷却内直接丢弃；通过则登记本次触发时间戳 */
    private static boolean allowSfx(RoundtableSession session, String speakerId, long now) {
        Long prev = session.getSfxLastAt().get(speakerId);
        if (prev != null && now - prev < SFX_COOLDOWN_MS) return false;
        session.getSfxLastAt().put(speakerId, now);
        return true;
    }

    private List<String> drainInterjections(RoundtableSession session) throws InterruptedException {
        List<String> pending = new ArrayList<>();
        session.getInterjections().drainTo(pending, MAX_INTERJECTIONS_PER_DRAIN);
        for (String text : pending) {
            long ts = System.currentTimeMillis();
            if (sendEvent(session, "turn_start", mapOf(
                    "speakerId", "user", "role", "user", "name", session.getUserNickname(),
                    "color", RoundtablePersonas.USER.getColor(), "ts", ts))) return null;
            if (sendEvent(session, "delta", mapOf("speakerId", "user", "text", text))) return null;
            session.addSpeech("user", session.getUserNickname(),
                    RoundtablePersonas.USER.getColor(), "user", text);
            if (sendEvent(session, "turn_end", mapOf("speakerId", "user", "ts", ts))) return null;
        }
        return pending;
    }

    private void emitMeta(RoundtableSession session) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("sessionId", session.getId());
        meta.put("topic", session.getTopic());
        meta.put("rounds", 0);
        meta.put("speakers", RosterBuilder.build(session));
        broadcast(session, "meta", meta);
    }

    /** 广播一个事件到总线；owner 已断连返回 true */
    private boolean broadcast(RoundtableSession session, String eventName, Object payload) {
        session.getBus().broadcast(eventName, payload);
        return !session.isOwnerConnected();
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return m;
    }
}
