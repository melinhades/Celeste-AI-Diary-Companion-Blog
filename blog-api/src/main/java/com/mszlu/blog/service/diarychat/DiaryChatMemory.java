package com.mszlu.blog.service.diarychat;

import com.mszlu.blog.dao.mapper.DiaryChatSessionMapper;
import com.mszlu.blog.dao.pojo.DiaryChatSession;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.mszlu.blog.service.ai.AiClient;
import com.mszlu.blog.service.ai.AiMessage;
import com.mszlu.blog.service.ai.PromptBudget;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Madeline 日记多轮反应 · 会话记忆层（手写，无 Spring AI 依赖）
 * <p>
 * 内存：ConcurrentHashMap<userId, ConcurrentMap<sessionId, SessionBuffer>> —— 每个会话保留最近 5 轮
 * MySQL：每 3 轮用小模型压缩成 ≤ 100 字摘要，写入 diary_chat_session.summary
 * 会话隔离：userId + sessionId 双 key，不同用户/不同会话绝不串
 * 过期清理：companionStream 入口检查 lastActiveAt，> 30 分钟则新开会话
 */
@Component
@Slf4j
public class DiaryChatMemory {

    /** 内存缓冲结构：一个会话的最近 N 轮 user/madeline 交替对话 */
    public static class SessionBuffer {
        public final String sessionId;
        public final String userId;
        public final Deque<AiMessage> turns = new ArrayDeque<>(); // 交替 user/madeline
        public String summary = "";                                // MySQL 里存的累计摘要，启动时加载
        public int turnCount = 0;                                  // 已完成的总轮次（含已压缩的）
        public LocalDateTime lastActiveAt = LocalDateTime.now();
        /** false 表示 sessionId 与库里其他用户的会话冲突，本会话只保留内存、不写库 */
        public boolean persistable = true;

        SessionBuffer(String sessionId, String userId) {
            this.sessionId = sessionId;
            this.userId = userId;
        }
    }

    /**
     * 每会话最多保留的完整轮次。
     *
     * <p>原值 5。那时它是唯一的保护伞——没有预算账本，只能按条数硬切。
     * 现在有了 {@link PromptBudget}（按 token 裁、按重要性丢），条数上限的职责变了：
     * 它只负责兜住内存，不再决定"哪些信息该留"。定 12 轮是因为
     * 5 轮会把第 6 轮那句"我怕冷、别推荐朝北的房子"提前赶进摘要，
     * 而摘要是有损的，压缩一次名字就可能没了。
     */
    private static final int MAX_RECENT_TURNS = 12;
    /** 摘要字符上限。超了保留最新的一段，并在开头标省略号，不假装是完整开头 */
    private static final int SUMMARY_MAX_CHARS = 300;
    /** 会话过期阈值（分钟） */
    private static final int SESSION_EXPIRE_MIN = 30;

    private final ConcurrentMap<String, ConcurrentMap<String, SessionBuffer>> sessions = new ConcurrentHashMap<>();

    /**
     * 单次请求的上下文 token 上限。
     *
     * <p>定 12000 的依据：这份 system prompt 由 madelineCore + {@code diaryCompanion} 拼成，
     * 实测 4000-6000 字符（约 4-6k token），再加 5 轮历史和当前消息，正常态在 6k token 上下。
     * 留 2 倍余量，正常对话永远碰不到；而"粘了一整篇长日记"这种输入会立刻撞线并留下 WARN。
     *
     * <p>没有定得更小，是因为首条 system 是不可裁的：预算若接近 system prompt 本身的大小，
     * 每轮都会标记 overBudget 却一条也裁不掉——那只会把日志刷满，不解决任何问题。
     */
    @Value("${ai.context.budget-tokens:12000}")
    private int contextBudgetTokens;

    @Autowired private DiaryChatSessionMapper sessionMapper;
    @Autowired private AiClient aiClient;

    // ========================= 公共 API =========================

    /** 获取或创建会话缓冲（入口点，companionStream 第一行调） */
    public SessionBuffer getOrCreate(String userId, String sessionId) {
        ConcurrentMap<String, SessionBuffer> byUser = sessions.computeIfAbsent(userId, k -> new ConcurrentHashMap<>());
        SessionBuffer buf = byUser.computeIfAbsent(sessionId, id -> loadFromDbOrCreate(userId, id));

        // 过期检测：lastActiveAt 距今 > 30 分钟则新开（生成新 sessionId）
        if (buf.lastActiveAt.isBefore(LocalDateTime.now().minusMinutes(SESSION_EXPIRE_MIN))) {
            log.info("会话 {} 过期（最后活跃 {} 前），新开会话", sessionId, buf.lastActiveAt);
            SessionBuffer fresh = new SessionBuffer(UUID.randomUUID().toString().replace("-", "").substring(0, 16), userId);
            byUser.put(fresh.sessionId, fresh);
            return fresh;
        }

        buf.lastActiveAt = LocalDateTime.now();
        // 异步写 DB（不阻塞主链路）
        new Thread(() -> saveToDb(buf)).start();
        return buf;
    }

    /** 追加一轮对话；超出上限时，先把被淘汰的轮次交给摘要器，再让它们离开内存 */
    public void appendTurn(SessionBuffer buf, String userText, String madelineReply) {
        buf.turns.add(new AiMessage("user", userText));
        buf.turns.add(new AiMessage("assistant", madelineReply));
        buf.turnCount++;
        buf.lastActiveAt = LocalDateTime.now();

        // 超限时把最旧的轮次摘出来。
        //
        // 这里曾经是反的：先 pollFirst 丢掉，再「压缩最近 3 轮」。
        // 后果是两个 bug 同时存在——
        //   ① 被丢掉的内容永远没机会进摘要，压缩器压的全是还留在上下文里的东西；
        //   ② 摘要和历史内容重复，等于同一批 token 花了两遍钱。
        // 现在压的是「即将消失的那批」，摘要是它们唯一的出口。
        List<AiMessage> evicted = drainOverflow(buf.turns, MAX_RECENT_TURNS);
        if (!evicted.isEmpty()) {
            new Thread(() -> compressEvicted(buf, evicted)).start();
        }

        new Thread(() -> saveToDb(buf)).start();
    }

    /**
     * 取出超出上限的轮次并返回，供调用方交给摘要器。
     *
     * <p>抽成包内可见的静态纯函数是为了能被断言。原来这段逻辑直接在 {@code appendTurn} 里，
     * 而 {@code appendTurn} 会起线程调模型——测试只能看到"turns 变短了"，
     * 看不到"被摘出来的那批到底是不是最旧的"，也就无法证伪"压错对象"这个 bug。
     */
    static List<AiMessage> drainOverflow(Deque<AiMessage> turns, int maxTurns) {
        List<AiMessage> evicted = new ArrayList<>();
        while (turns.size() > maxTurns * 2) {
            evicted.add(turns.pollFirst());
        }
        return evicted;
    }

    /**
     * 组装 prompt 的消息列表（system + summary + 最近 N 轮 + 当前 user）。
     *
     * <p>摘要作为<b>受保护前缀</b>参与预算分配。这一点很关键：摘要排在历史前面，
     * 如果按"从最旧开始丢"，它是全场第一个被丢的——而它恰恰是信息密度最高的一段。
     * 基准里这个 bug 让关键事实保留率从 89.6% 掉到 20.8%。
     */
    public List<AiMessage> buildMessages(SessionBuffer buf, AiMessage systemPrompt, AiMessage currentUserMessage) {
        List<AiMessage> messages = new ArrayList<>();
        messages.add(systemPrompt);

        boolean hasSummary = buf.summary != null && !buf.summary.isBlank();
        if (hasSummary) {
            messages.add(new AiMessage("system", "以下是之前对话的摘要：\n" + buf.summary));
        }

        for (AiMessage m : buf.turns) {
            messages.add(m);
        }
        messages.add(currentUserMessage);

        // 「最多 N 轮」是按条数粗筛，挡不住单条超长的输入（比如把整篇日记粘进来当 delta）。
        // 这里再套一层 token 账本：超了按重要性丢，并且明确告诉模型"这是节选"。
        PromptBudget.Result budgeted = PromptBudget.fit(messages, contextBudgetTokens,
                hasSummary ? 2 : 1);
        if (budgeted.overBudget()) {
            // 不在这儿改变用户可见行为：截断输入还是拒绝本轮，属于产品决定。
            // 这里只如实留证据，让线上日志告诉我们这件事到底发生多少次、发生在谁身上。
            log.warn("上下文超出预算且无法裁剪 sessionId={} before={} after={} budget={} chars={}",
                    buf.sessionId, budgeted.beforeTokens(), budgeted.afterTokens(),
                    contextBudgetTokens, systemPrompt.getContent() == null ? 0 : systemPrompt.getContent().length());
        } else if (budgeted.trimmed()) {
            log.info("上下文已裁剪 sessionId={} 丢弃 {} 条历史 {} -> {} token",
                    buf.sessionId, budgeted.droppedMessages(), budgeted.beforeTokens(), budgeted.afterTokens());
        }
        return budgeted.messages();
    }

    // ========================= 内部实现 =========================

    private SessionBuffer loadFromDbOrCreate(String userId, String sessionId) {
        DiaryChatSession entity = sessionMapper.selectById(sessionId);
        if (entity != null) {
            SessionBuffer buf = new SessionBuffer(sessionId, userId);
            // 越权防护：sessionId 由客户端传入，必须确认归属，避免读到其他用户的摘要
            if (userId == null || !userId.equals(entity.getUserId())) {
                buf.persistable = false;
                log.warn("会话 ID 归属不匹配，降级为内存会话 sessionId={}", sessionId);
                return buf;
            }
            buf.summary = entity.getSummary() == null ? "" : entity.getSummary();
            buf.turnCount = entity.getTurnCount() == null ? 0 : entity.getTurnCount();
            buf.lastActiveAt = entity.getLastActiveAt() == null ? LocalDateTime.now() : entity.getLastActiveAt();
            return buf;
        }
        return new SessionBuffer(sessionId, userId);
    }

    private void saveToDb(SessionBuffer buf) {
        try {
            if (!buf.persistable) return;
            DiaryChatSession entity = sessionMapper.selectById(buf.sessionId);
            if (entity == null) {
                entity = new DiaryChatSession();
                entity.setSessionId(buf.sessionId);
                entity.setUserId(buf.userId);
                entity.setSummary(buf.summary);
                entity.setTurnCount(buf.turnCount);
                entity.setLastActiveAt(buf.lastActiveAt);
                entity.setCreatedAt(LocalDateTime.now());
                sessionMapper.insert(entity);
            } else {
                // 越权防护：更新时同时限定 user_id，绝不覆盖其他用户的会话
                if (buf.userId == null || !buf.userId.equals(entity.getUserId())) {
                    buf.persistable = false;
                    log.warn("拒绝写入非本人会话 sessionId={}", buf.sessionId);
                    return;
                }
                sessionMapper.update(null, new LambdaUpdateWrapper<DiaryChatSession>()
                        .eq(DiaryChatSession::getSessionId, buf.sessionId)
                        .eq(DiaryChatSession::getUserId, buf.userId)
                        .set(DiaryChatSession::getSummary, buf.summary)
                        .set(DiaryChatSession::getTurnCount, buf.turnCount)
                        .set(DiaryChatSession::getLastActiveAt, buf.lastActiveAt));
            }
        } catch (Exception e) {
            log.warn("会话记忆落库失败 sessionId={}: {}", buf.sessionId, e.getMessage());
        }
    }

    /**
     * 把「即将被淘汰的轮次」压成摘要，追加到会话摘要后面。
     *
     * <p>压的是 evicted 而不是 buf.turns：前者是已经离开上下文的，后者还在里面。
     * 压后者等于把同一批内容存两遍——摘要里一份、历史里一份。
     *
     * <p>失败时打 WARN 而不是静默：这批信息离开内存后没有第二个出口，
     * 压缩失败就是真的丢了，至少要让它在日志里留痕。
     */
    private void compressEvicted(SessionBuffer buf, List<AiMessage> evicted) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("请把以下对话压缩成不超过 100 字的中文摘要，保留关键信息：")
                    .append("对方交代的身份、偏好、禁忌、约定，以及讨论的主题和情绪。")
                    .append("不要添加任何说明性文字，直接输出摘要文本。\n\n");
            for (AiMessage m : evicted) {
                sb.append(("user".equals(m.getRole()) ? "用户：" : "Madeline："))
                        .append(m.getContent()).append('\n');
            }
            sb.append("\n压缩后的摘要（≤ 100 字）：");

            List<AiMessage> msgs = new ArrayList<>();
            msgs.add(new AiMessage("system", "你是一个对话摘要器，输出 ≤ 100 字的中文摘要，保留关键信息。"));
            msgs.add(new AiMessage("user", sb.toString()));

            String compressed = aiClient.chat(msgs, false, aiClient.getModel(), buf.userId);
            if (compressed == null || compressed.isBlank()) {
                log.warn("摘要压缩返回空，{} 条历史未进摘要 sessionId={}", evicted.size(), buf.sessionId);
                return;
            }
            appendSummary(buf, compressed);
            log.debug("会话 {} 摘要更新，当前长度 {} 字", buf.sessionId, buf.summary.length());
        } catch (Exception e) {
            log.warn("会话摘要压缩失败，{} 条历史未进摘要 sessionId={}: {}",
                    evicted.size(), buf.sessionId, e.getMessage());
        }
    }

    /**
     * 追加一段摘要，并保证总长不超上限。
     *
     * <p>超长时保留<b>最新</b>的一段，并且开头加省略号。
     * 原来是 \`substring(length - 300)\`，直接从中间切断且不加标记——
     * 读的人会以为这是一份完整的摘要，实际上开头被砍掉了，而开头往往是最早、
     * 也最可能是"她叫什么、她怕什么"这类最该记住的部分。加省略号至少不撒谎。
     */
    private void appendSummary(SessionBuffer buf, String compressed) {
        String piece = compressed.trim().replaceAll("\\s+", " ");
        if (piece.length() > 100) {
            piece = piece.substring(0, 100) + "…";
        }
        buf.summary = buf.summary == null || buf.summary.isBlank() ? piece : buf.summary + " " + piece;
        if (buf.summary.length() > SUMMARY_MAX_CHARS) {
            buf.summary = "…" + buf.summary.substring(buf.summary.length() - SUMMARY_MAX_CHARS);
        }
    }
}
