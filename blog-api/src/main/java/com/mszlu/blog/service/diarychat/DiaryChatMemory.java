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
import java.util.stream.Collectors;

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

    /** 每会话最多保留的完整轮次（最近 N 轮） */
    private static final int MAX_RECENT_TURNS = 5;
    /** 每积累多少轮压缩一次摘要 */
    private static final int COMPRESS_EVERY = 3;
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

    /** 追加一轮对话 → 触发摘要压缩检查 */
    public void appendTurn(SessionBuffer buf, String userText, String madelineReply) {
        buf.turns.add(new AiMessage("user", userText));
        buf.turns.add(new AiMessage("assistant", madelineReply));
        buf.turnCount++;
        buf.lastActiveAt = LocalDateTime.now();

        // 超过 MAX_RECENT_TURNS：淘汰最旧的一轮（一 user + 一 assistant）
        while (buf.turns.size() > MAX_RECENT_TURNS * 2) {
            buf.turns.pollFirst();
            buf.turns.pollFirst();
        }

        // 压缩检查：每 COMPRESS_EVERY 轮触发一次
        if (buf.turnCount % COMPRESS_EVERY == 0) {
            new Thread(() -> tryCompress(buf)).start();
        }

        new Thread(() -> saveToDb(buf)).start();
    }

    /** 组装 prompt 的消息列表（system + summary + 最近 N 轮 + 当前 user） */
    public List<AiMessage> buildMessages(SessionBuffer buf, AiMessage systemPrompt, AiMessage currentUserMessage) {
        List<AiMessage> messages = new ArrayList<>();
        messages.add(systemPrompt);

        if (buf.summary != null && !buf.summary.isBlank()) {
            messages.add(new AiMessage("system", "以下是之前对话的简要摘要（≤ 100 字）：\n" + buf.summary));
        }

        for (AiMessage m : buf.turns) messages.add(m);
        messages.add(currentUserMessage);

        // 「最多 5 轮」是按条数粗筛，挡不住单条超长的输入（比如把整篇日记粘进来当 delta）。
        // 这里再套一层 token 账本：超了从最旧的历史开始丢，并且明确告诉模型"这是节选"。
        // 注意只能裁中间的历史——首条 system（人设 + 当前输入）和末条（当前消息）都受保护，
        // 所以如果 input 本身就超大，账本不会硬裁，只会把 overBudget 标出来。
        PromptBudget.Result budgeted = PromptBudget.fit(messages, contextBudgetTokens);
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

    /** 用 aiClient.chat（小模型，便宜快速）把最近 3 轮压缩成 ≤ 100 字摘要，累加到已有 summary 后面 */
    private void tryCompress(SessionBuffer buf) {
        try {
            List<AiMessage> recent = buf.turns.stream()
                    .skip(Math.max(0, buf.turns.size() - COMPRESS_EVERY * 2))
                    .collect(Collectors.toList());

            StringBuilder sb = new StringBuilder();
            sb.append("请将以下对话压缩成不超过 100 字的中文摘要，保留关键信息（讨论的主题、情绪、关键观点），" +
                    "不要添加任何说明性文字，直接输出摘要文本。\n\n");
            for (AiMessage m : recent) {
                sb.append((m.getRole().equals("user") ? "用户：" : "Madeline：")).append(m.getContent()).append('\n');
            }
            sb.append("\n压缩后的摘要（≤ 100 字）：");

            List<AiMessage> msgs = new ArrayList<>();
            msgs.add(new AiMessage("system", "你是一个对话摘要器，输出 ≤ 100 字的中文摘要，保留关键信息。"));
            msgs.add(new AiMessage("user", sb.toString()));

            String compressed = aiClient.chat(msgs, false, aiClient.getModel(), buf.userId);
            if (compressed == null || compressed.isBlank()) return;
            compressed = compressed.trim().replaceAll("\\s+", " ").length() > 100
                    ? compressed.trim().substring(0, 100) + "…"
                    : compressed.trim();

            buf.summary = (buf.summary.isBlank() ? "" : buf.summary + " ") + compressed;
            if (buf.summary.length() > 300) buf.summary = buf.summary.substring(buf.summary.length() - 300);
            log.debug("会话 {} 摘要压缩完成，当前长度 {} 字", buf.sessionId, buf.summary.length());
        } catch (Exception e) {
            log.warn("会话摘要压缩失败 sessionId={}: {}", buf.sessionId, e.getMessage());
        }
    }
}
