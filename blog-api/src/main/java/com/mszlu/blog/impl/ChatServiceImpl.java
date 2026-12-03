package com.mszlu.blog.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mszlu.blog.dao.mapper.ChatMessageMapper;
import com.mszlu.blog.dao.mapper.ReminderMapper;
import com.mszlu.blog.dao.pojo.ChatMessage;
import com.mszlu.blog.dao.pojo.Memory;
import com.mszlu.blog.dao.pojo.Persona;
import com.mszlu.blog.dao.pojo.Reminder;
import com.mszlu.blog.dao.pojo.SysUser;
import com.mszlu.blog.service.AgentTraceService;
import com.mszlu.blog.service.ChatService;
import com.mszlu.blog.service.DiaryService;
import com.mszlu.blog.service.MemoryService;
import com.mszlu.blog.service.PersonaService;
import com.mszlu.blog.service.ai.AiClient;
import com.mszlu.blog.service.ai.AiMessage;
import com.mszlu.blog.service.ai.PromptBuilder;
import com.mszlu.blog.utils.EmotionKeys;
import com.mszlu.blog.utils.UserThreadLocal;
import com.mszlu.blog.vo.Result;
import com.mszlu.blog.vo.params.ChatMessageVo;
import com.mszlu.blog.vo.params.ChatParam;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
public class ChatServiceImpl implements ChatService {

    /** 短期记忆：带入最近几轮对话 */
    private static final int HISTORY_ROUNDS = 10;

    /** 降级轮只带最近这几轮：小模型的上下文预算要留给短人设，塞满十轮它更容易跑偏 */
    private static final int COMPACT_HISTORY_ROUNDS = 3;

    /** 降级告知文案：不暴露模型名，只说"这次不太一样"，用户才知道不是人设崩了 */
    private static final String DEGRADED_NOTICE = "这次线路有点挤，我换了个办法答，可能没平时那么像她";

    @Autowired
    private ChatMessageMapper chatMessageMapper;
    @Autowired
    private ReminderMapper reminderMapper;
    @Autowired
    private AgentTraceService agentTraceService;
    @Autowired
    private PersonaService personaService;
    @Autowired
    private MemoryService memoryService;
    @Autowired
    private DiaryService diaryService;
    @Autowired
    private AiClient aiClient;
    @Autowired
    private RedisTemplate<String, String> redisTemplate;

    /** acquireIdem 的重复哨兵：同一个 clientMsgId 已有请求在处理 */
    private static final String IDEM_DUPLICATE = "__duplicate__";

    @Override
    public Result chat(ChatParam param) {
        if (param == null) {
            return Result.fail(400, "参数错误");
        }
        SysUser user = UserThreadLocal.get();
        if (user == null) {
            return Result.fail(403, "未登录，请先登录");
        }
        String userId = user.getId();
        String content = param.getContent();
        if (content == null || content.trim().isEmpty()) {
            return Result.fail(400, "说点什么吧");
        }

        // 0. 弱网/双击幂等：同一个 clientMsgId 只放行一次；Redis 抖动时降级为不限流
        String idemKey = acquireIdem(userId, param.getClientMsgId());
        if (IDEM_DUPLICATE.equals(idemKey)) {
            return Result.fail(429, "上一条还在处理中，别急～");
        }

        // 1. 人设 + 记忆检索
        Persona persona = personaService.getActive(userId);
        List<Memory> memories = memoryService.getRelevant(userId, content);

        // 2. 组装消息：system(人设+记忆) + 最近10轮 + 当前消息
        List<AiMessage> messages = new ArrayList<>();
        messages.add(new AiMessage("system", PromptBuilder.chatSystem(persona, memories)));

        // 2.5 RAG 知识库检索：她的日记分片 + 记忆，相关才拼入
        List<com.mszlu.blog.vo.ContextChunk> context = memoryService.searchContext(userId, content, 5);
        if (!context.isEmpty()) {
            messages.add(new AiMessage("system", PromptBuilder.contextBlock(context)));
        }

        // 2.6 最近情绪画像：让她的关心接得上用户昨天/前天的状态
        String emotionNote = diaryService.recentEmotionNote(userId);
        if (emotionNote != null && !emotionNote.isEmpty()) {
            messages.add(new AiMessage("system", PromptBuilder.emotionBlock(emotionNote)));
        }

        List<ChatMessage> history = recentHistory(userId);
        for (ChatMessage h : history) {
            messages.add(new AiMessage(h.getRole(), h.getContent()));
        }
        messages.add(new AiMessage("user", content));

        // 降级轮的替身消息：短人设 + 最近几轮。
        // 主模型被限流时下游是 7B/8B，几千字完整人设它撑不住——只会抓住「焦虑」
        // 「第三人称自称」这些字面规则，输出固定的「她有点紧张」并且情绪一律「不安」。
        // 短版人设把这两条换成了反向约束，实测同样输入能正常回「嗨！最近还好吗？」+「默认」。
        List<AiMessage> compact = new ArrayList<>();
        compact.add(new AiMessage("system", PromptBuilder.chatSystemCompact(persona, memories)));
        int from = Math.max(0, history.size() - COMPACT_HISTORY_ROUNDS * 2);
        for (ChatMessage h : history.subList(from, history.size())) {
            compact.add(new AiMessage(h.getRole(), h.getContent()));
        }
        compact.add(new AiMessage("user", content));

        // 3. 调 AI（JSON 模式：回复 + 情绪一起给）
        // 用 QUICK 预算：这是「回一句话」，正常 1-3s 就该回。主模型排队时不该陪它等满 30s，
        // 9s 没动静就换备选——备选实测 1.3s 就能出话，用户感知从「卡死」变「慢了一点」。
        AiClient.AiReply aiReply = aiClient.chatDetailed(messages, compact, true, aiClient.getModel(), userId, 0,
                AiClient.Budget.QUICK);
        String raw = aiReply.content;
        if (raw == null) {
            releaseIdem(idemKey);
            return Result.fail(500, "它这会儿不想说话（AI 调用失败），稍后再试");
        }
        String reply = raw.trim();
        String emotion = "默认";
        boolean feather = false;
        try {
            com.alibaba.fastjson.JSONObject obj = com.alibaba.fastjson.JSON.parseObject(reply);
            String r = obj.getString("reply");
            if (r != null && !r.isBlank()) reply = r.trim();
            String em = obj.getString("emotion");
            // 白名单：19 键并集 + 中文七词别名；输出仍是原来的中文标签
            String label = EmotionKeys.madelineLabel(em);
            if (label != null) emotion = label;
            // AI 主动发起金羽毛呼吸邀请（提示词约束为低情绪漩涡场景才 true）
            feather = obj.getBooleanValue("feather");
            // 提醒工具：对方托付了"到点叫我"就落 reminder 表，到期由定时任务派发
            saveReminderIfAny(userId, obj, content);
        } catch (Exception e) {
            // JSON 解析失败：当作纯文本回复，情绪回落默认
        }

        // 兜底：如果 reply 为空或仍是 JSON 垃圾，重试一次（非 JSON 模式）
        // 用 compact 而不是完整 messages：走到这一步说明模型已经没吐出可用 JSON，
        // 再喂一遍几千字人设大概率还是同样的结果，短人设反而更容易拿到一句人话。
        if (reply.isEmpty() || reply.startsWith("{")) {
            String fallback = aiClient.chatQuick(compact, false, aiClient.getModel(), userId);
            if (fallback != null && !fallback.isBlank()) {
                reply = fallback.trim();
                emotion = "默认";
            } else {
                reply = "嗯……我在听，你继续说？";
            }
        }

        // 4. 落库（只存纯回复，不存 JSON）
        long now = System.currentTimeMillis();
        saveMessage(userId, "user", content, now);
        saveMessage(userId, "assistant", reply, now + 1);

        // 5. 记忆维护：标记本次用到的记忆 + 异步提取新记忆
        memoryService.markMentioned(memories);
        memoryService.extractAsync(userId, content, reply);

        // 6. 返回
        ChatMessageVo vo = new ChatMessageVo();
        vo.setRole("assistant");
        vo.setContent(reply);
        vo.setEmotion(emotion);
        vo.setFeather(feather);
        vo.setPersonaName(persona.getName());
        vo.setCreateDate(now);
        // 降级可见：静默降级最坑——用户会以为"她今天就是这样"，而不是"今天没连上她"
        if (aiReply.degraded) {
            log.warn("本轮回复由降级模型产生 userId={}, model={}, reason={}",
                    userId, aiReply.model, aiReply.reason);
            vo.setNotice(DEGRADED_NOTICE);
        }
        return Result.success(vo);
    }

    @Override
    public Result history(Integer limit, String beforeId) {
        SysUser user = UserThreadLocal.get();
        int size = (limit == null || limit <= 0) ? 50 : Math.min(limit, 50);
        LambdaQueryWrapper<ChatMessage> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(ChatMessage::getUserId, user.getId());
        // 游标分页：ID 为雪花算法生成的定长数字串，字典序与时间序一致，可直接用 lt 取更早的消息
        if (beforeId != null && !beforeId.isBlank()) {
            wrapper.lt(ChatMessage::getId, beforeId);
        }
        wrapper.orderByDesc(ChatMessage::getId);
        wrapper.last("limit " + size);
        List<ChatMessage> messages = chatMessageMapper.selectList(wrapper);
        Collections.reverse(messages);

        String personaName = personaService.getActive(user.getId()).getName();
        List<ChatMessageVo> vos = new ArrayList<>();
        for (ChatMessage m : messages) {
            ChatMessageVo vo = new ChatMessageVo();
            vo.setId(m.getId());
            vo.setRole(m.getRole());
            vo.setContent(m.getContent());
            vo.setPersonaName(personaName);
            vo.setCreateDate(m.getCreateDate());
            vos.add(vo);
        }
        return Result.success(vos);
    }

    /** 最近 N 轮，按时间正序返回 */
    private List<ChatMessage> recentHistory(String userId) {
        LambdaQueryWrapper<ChatMessage> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(ChatMessage::getUserId, userId);
        wrapper.orderByDesc(ChatMessage::getCreateDate);
        wrapper.last("limit " + HISTORY_ROUNDS * 2);
        List<ChatMessage> list = chatMessageMapper.selectList(wrapper);
        Collections.reverse(list);
        return list;
    }

    /** 解析 AI 回复里的 reminder 工具字段并落库；解析失败静默跳过（提醒永远不能弄丢对话） */
    private void saveReminderIfAny(String userId, com.alibaba.fastjson.JSONObject obj, String userContent) {
        long t0 = System.currentTimeMillis();
        try {
            com.alibaba.fastjson.JSONObject rm = obj.getJSONObject("reminder");
            if (rm == null) return;
            String at = rm.getString("at");
            String text = rm.getString("text");
            if (at == null || text == null || text.isBlank()) return;
            java.time.LocalDateTime due;
            try {
                due = java.time.LocalDateTime.parse(at.trim(),
                        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
            } catch (Exception parseError) {
                agentTraceService.record("chat", null, userId, "tool_reminder",
                        "user=" + userContent, "时间解析失败: " + at, System.currentTimeMillis() - t0);
                return;
            }
            long dueMs = due.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
            if (dueMs <= System.currentTimeMillis()) return; // 过去时间不设
            Reminder reminder = new Reminder();
            reminder.setUserId(userId);
            reminder.setContent(text.trim());
            reminder.setRemindAt(dueMs);
            reminder.setStatus(0);
            reminder.setCreateDate(System.currentTimeMillis());
            reminderMapper.insert(reminder);
            agentTraceService.record("chat", null, userId, "tool_reminder",
                    "user=" + userContent, "set at=" + at + " text=" + text.trim(),
                    System.currentTimeMillis() - t0);
        } catch (Exception e) {
            log.warn("提醒工具解析失败（忽略）: {}", e.getMessage());
        }
    }

    private void saveMessage(String userId, String role, String content, long createDate) {
        ChatMessage message = new ChatMessage();
        message.setUserId(userId);
        message.setRole(role);
        message.setContent(content);
        message.setCreateDate(createDate);
        chatMessageMapper.insert(message);
    }

    /**
     * 弱网 / 双击幂等：同一个 clientMsgId 在 120 秒内只放行一次。
     * 返回 null = 未启用或 Redis 异常（降级放行）；返回哨兵 = 重复请求。
     */
    private String acquireIdem(String userId, String rawClientMsgId) {
        String cid = sanitizeClientMsgId(rawClientMsgId);
        if (cid == null) return null;
        String key = "chat:idem:" + userId + ":" + cid;
        try {
            Boolean first = redisTemplate.opsForValue()
                    .setIfAbsent(key, "1", 120, TimeUnit.SECONDS);
            return Boolean.TRUE.equals(first) ? key : IDEM_DUPLICATE;
        } catch (Exception e) {
            log.warn("聊天幂等键写入失败，本次放行: {}", e.getMessage());
            return null;
        }
    }

    private void releaseIdem(String key) {
        if (key == null || IDEM_DUPLICATE.equals(key)) return;
        try {
            redisTemplate.delete(key);
        } catch (Exception e) {
            log.warn("聊天幂等键释放失败（等待 TTL 自动过期）: {}", e.getMessage());
        }
    }

    private String sanitizeClientMsgId(String raw) {
        if (raw == null) return null;
        String s = raw.trim().replaceAll("[^A-Za-z0-9_-]", "");
        if (s.isEmpty()) return null;
        return s.length() > 64 ? s.substring(0, 64) : s;
    }
}
