package com.mszlu.blog.impl;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.mszlu.blog.dao.mapper.DiaryMapper;
import com.mszlu.blog.dao.mapper.DiaryChatLogMapper;
import com.mszlu.blog.dao.mapper.DiaryCompanionMapper;
import com.mszlu.blog.dao.mapper.EmotionStateMapper;
import com.mszlu.blog.dao.mapper.HeartCrystalMapper;
import com.mszlu.blog.dao.pojo.*;
import com.mszlu.blog.service.AgentTraceService;
import com.mszlu.blog.service.DiaryService;
import com.mszlu.blog.service.MemoryService;
import com.mszlu.blog.service.PersonaService;
import com.mszlu.blog.service.ProactiveService;
import com.mszlu.blog.service.PromptVersionService;
import com.mszlu.blog.service.SysUserService;
import com.mszlu.blog.service.ai.AiClient;
import com.mszlu.blog.service.ai.AiMessage;
import com.mszlu.blog.service.ai.AiTraceRecorder;
import com.mszlu.blog.service.ai.SseReplayBuffer;
import com.mszlu.blog.service.ai.PromptBuilder;
import com.mszlu.blog.service.ai.BadelineStageRules;
import com.mszlu.blog.service.diarychat.*;
import com.mszlu.blog.dao.pojo.DiaryChatLog;
import com.mszlu.blog.dao.pojo.DiaryChatSession;
import com.mszlu.blog.utils.EmotionKeys;
import com.mszlu.blog.utils.UserThreadLocal;
import com.mszlu.blog.vo.Result;
import com.mszlu.blog.vo.params.ChatTurn;
import com.mszlu.blog.vo.params.CompanionParam;
import com.mszlu.blog.vo.params.DiaryParam;
import com.mszlu.blog.vo.params.DiarySearchParam;
import com.mszlu.blog.vo.params.HeartItem;
import com.mszlu.blog.vo.params.TypingSignal;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * 日记服务实现
 */
@Service
@Slf4j
public class DiaryServiceImpl implements DiaryService {

    /** 日记内容入库上限，超长截断（防拖垮存储与 AI 调用） */
    private static final int MAX_CONTENT_LENGTH = 5000;
    /** 列表分页单页最大条数，防止前端传超大 pageSize 拖垮查询 */
    private static final int MAX_PAGE_SIZE = 50;
    /**
     * 流式反馈行首情绪标记容错正则：
     * 标准写法 [emotion:不安]，也兜住模型偶尔写错的 [不安] / [emotion：不安]。
     * 认伴侣七种中文标签 + 19 键并集的英文键（中文七词仍是别名），避免误剥正文里的方括号内容。
     */
    private static final java.util.regex.Pattern STREAM_EMOTION_PREFIX = java.util.regex.Pattern.compile(
            "^\\s*\\[\\s*(?:emotion\\s*[:：]\\s*)?(默认|不安|惊讶|怨恨|不开心|可爱|无语|[A-Za-z][A-Za-z0-9_-]{0,19})\\s*\\]\\s*");
    /**
     * Badeline 行首情绪标记（英文键 [emotion:sad]），阻塞版与流式版共用同一份口径。
     * 流式下必须等右括号出现再放行，避免标记漏进正文。
     */
    private static final java.util.regex.Pattern BADELINE_EMOTION_PREFIX = java.util.regex.Pattern.compile(
            "^\\s*\\[emotion\\s*[:：]\\s*([a-zA-Z][a-zA-Z0-9_-]{0,19})\\]\\s*");
    /**
     * 正文里的句内情绪切换标记（AI 自行判断插入）：[m:不安] / [m：不安]，
     * 兼容模型误写成 [emotion:不安] 的情况。落库与记忆提取前必须剥掉，用户永远看不到。
     */
    private static final java.util.regex.Pattern INLINE_MOOD_MARKER = java.util.regex.Pattern.compile(
            "\\[\\s*(?:m|emotion)\\s*[:：]\\s*(默认|不安|惊讶|怨恨|不开心|可爱|无语)\\s*\\]");
    /** 流式句子的强制切分阈值：没有句末标点时，最多攒这么多字就先检查下发 */
    private static final int MAX_SENTENCE_CHARS = 40;

    /**
     * 每日明信片缓存：key = userId#yyyy-MM-dd，一天只生成一次。
     * <p>
     * 这个接口每次都是「读昨天日记 → 拼提示词 → 调一次 LLM」，而日记页每次打开都会请求它
     * （封面那张明信片要显示内容）。线上跨境一次 5~15 秒，等于每次进页面都白等一次生成；
     * 前端虽有 localStorage 当天缓存，但换设备、清缓存、换账号都会重新触发。
     * 缓存到当天结束（自然日切分，与「每日」语义一致），重启丢失只影响一次生成。
     */
    private final java.util.Map<String, CachedPostcard> postcardCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** 明信片缓存条目：过期时刻取当天 24:00 的时间戳 */
    private static final class CachedPostcard {
        private final String userName;
        private final String message;
        private final boolean hasDiary;
        private final long expireAt;

        private CachedPostcard(String userName, String message, boolean hasDiary, long expireAt) {
            this.userName = userName;
            this.message = message;
            this.hasDiary = hasDiary;
            this.expireAt = expireAt;
        }
    }

    @Autowired
    private DiaryMapper diaryMapper;

    @Autowired
    private DiaryWrites diaryWrites;

    @Autowired
    private HeartCrystalMapper heartCrystalMapper;

    @Autowired
    private DiaryCompanionMapper diaryCompanionMapper;

    @Autowired
    private PersonaService personaService;

    @Autowired
    private MemoryService memoryService;

    @Autowired
    private AiClient aiClient;
    @Autowired
    private AiTraceRecorder aiTraceRecorder;
    /** 断流续读缓冲：已下发帧按 seq 留一小段时间，客户端带 afterSeq 回来只补缺口 */
    @Autowired
    private SseReplayBuffer sseReplayBuffer;

    @Autowired
    @Qualifier("aiExecutor")
    private Executor aiExecutor;

    @Autowired
    private BadelineStageRules badelineStageRules;

    @Autowired
    private SysUserService sysUserService;

    // ===== v1 扩展组件（Madeline 日记多轮实时反应） =====
    @Autowired private DiaryChatInterruptManager interruptManager;
    @Autowired private DiaryChatMemory chatMemory;
    @Autowired private DiaryChatLogService chatLogService;
    @Autowired private AgentTraceService agentTraceService;
    @Autowired private PromptVersionService promptVersionService;
    @Autowired private DiaryChatPersonaChecker personaChecker;
    @Autowired private DiaryChatEmotionExtractor emotionExtractor;
    @Autowired private DiaryChatIntentClassifier intentClassifier;
    @Autowired private ProactiveService proactiveService;
    @Autowired private EmotionStateMapper emotionStateMapper;
    @Autowired private DiaryChatLogMapper chatLogMapper;

    // ===== 前处理缓存（深度审计第二步） =====
    // 预跑重启时 draft 变化很小（多写 20 字），情绪/意图/RAG 结果大概率相同。
    // 用 draft 前 60 字做 key，TTL 5 分钟，避免重复跑 AI。
    private static final java.util.concurrent.ConcurrentHashMap<String, CacheEntry<?>> PRE_PROCESS_CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long CACHE_TTL_MS = 5 * 60 * 1000L;
    private static final int CACHE_PREFIX_LEN = 60;

    private static class CacheEntry<T> {
        final T value;
        final long expireAt;
        CacheEntry(T value) { this.value = value; this.expireAt = System.currentTimeMillis() + CACHE_TTL_MS; }
        boolean isExpired() { return System.currentTimeMillis() > expireAt; }
    }

    @SuppressWarnings("unchecked")
    private <T> T getCached(String key) {
        CacheEntry<?> e = PRE_PROCESS_CACHE.get(key);
        if (e == null) return null;
        if (e.isExpired()) { PRE_PROCESS_CACHE.remove(key); return null; }
        return (T) e.value;
    }
    private <T> void putCached(String key, T value) {
        PRE_PROCESS_CACHE.put(key, new CacheEntry<>(value));
    }
    private String cacheKey(String prefix, String userId, String draft) {
        String head = draft.length() > CACHE_PREFIX_LEN ? draft.substring(0, CACHE_PREFIX_LEN) : draft;
        return prefix + ":" + userId + ":" + head.hashCode();
    }

    @Override
    public Result save(DiaryParam param) {
        String userId = UserThreadLocal.get().getId();
        Date now = new Date();
        Diary diary = new Diary();
        diary.setUserId(userId);
        // 梦境日记与普通日记分开存储：仅当显式传 dream 时为梦境，其余（含历史数据）一律普通日记
        diary.setType("dream".equals(param.getType()) ? "dream" : "day");
        String title = param.getTitle();
        if (title != null && title.length() > 255) title = title.substring(0, 255);
        diary.setTitle(title);
        // 内容长度上限：超长截断，防止拖垮入库与下游 AI 调用
        String content = param.getContent();
        if (content != null && content.length() > MAX_CONTENT_LENGTH) {
            content = content.substring(0, MAX_CONTENT_LENGTH);
        }
        diary.setContent(content);
        diary.setUpdateDate(now);

        Result saved = diaryWrites.once(userId, param, () -> persistDiary(userId, param, diary, now));
        if (!saved.isSuccess() || diary.getId() == null || Boolean.TRUE.equals(param.getPauseCompanion())) {
            return saved;
        }

        // 情绪分析：仅普通日记异步跑（结果落库供次日对话/周月汇总）；梦境不进白天情绪统计
        if (!"dream".equals(diary.getType())) {
            analyzeEmotionAsync(userId, diary.getId(), content);
        }

        // 保存成功后异步提取记忆：日记是单边内容，走专门的日记提取规则（不再传空 aiReply 套对话模式）
        memoryService.extractDiaryAsync(userId, diary.getId(), content);

        // 日记分片 + 向量化，进 RAG 知识库（异步，不阻塞保存）
        memoryService.chunkDiary(userId, diary.getId(), diary.getTitle(), content);

        return Result.success(diary.getId());
    }

    private Result persistDiary(String userId, DiaryParam param, Diary diary, Date now) {
        if (param.getId() != null && !param.getId().isEmpty()) {
            // 更新：必须带 userId 归属条件，防止改到别人的日记
            diary.setId(param.getId());
            com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Diary> uw =
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<>();
            uw.eq(Diary::getId, param.getId());
            uw.eq(Diary::getUserId, userId);
            int rows = diaryMapper.update(diary, uw);
            if (rows == 0) {
                // 不区分"不存在"与"无权限"，统一按不存在返回，防信息探测
                return Result.fail(404, "日记不存在");
            }
        } else {
            // 新增：只有新增才写创建时间，编辑不改写（否则时间衰减/昨日日报/情绪轨迹都会错位）
            diary.setCreateDate(now);
            diaryMapper.insert(diary);
            try {
                sysUserService.grantDiaryBerry(userId);
            } catch (Exception e) {
                log.warn("日记保存成功但草莓奖励失败 userId={} diaryId={}", userId, diary.getId(), e);
            }
        }

        return Result.success(diary.getId());
    }

    /** 保存后异步做结构化情绪分析并写回日记行；走 AI 专用线程池，失败打 warn 便于排障 */
    private void analyzeEmotionAsync(String userId, String diaryId, String content) {
        if (content == null || content.trim().isEmpty()) return;
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            boolean traceOwner = aiTraceRecorder.begin("diary_emotion", userId, diaryId);
            boolean ok = false;
            try {
                String snippet = content.substring(0, Math.min(1500, content.length()));
                java.util.List<AiMessage> msgs = new java.util.ArrayList<>();
                msgs.add(new AiMessage("user", PromptBuilder.emotionAnalyze(snippet)));
                String reply = aiClient.chatQuick(msgs, true, aiClient.getModel(), userId);
                java.util.Map<String, Object> data = parseEmotionReply(reply, snippet);
                Diary upd = new Diary();
                upd.setId(diaryId);
                upd.setEmotion(String.valueOf(data.get("topEmotion")));
                upd.setEmotionDetail(JSON.toJSONString(data));
                diaryMapper.updateById(upd);
                java.util.Map<String, Object> scoreMeta = new java.util.LinkedHashMap<>();
                scoreMeta.put("topEmotion", data.get("topEmotion"));
                scoreMeta.put("valence", data.get("valence"));
                scoreMeta.put("events", data.get("events"));
                aiTraceRecorder.score("情绪强度(1-5)",
                        data.get("intensity") == null ? null : Double.valueOf(String.valueOf(data.get("intensity"))),
                        scoreMeta);
                ok = true;
            } catch (Exception e) {
                log.warn("日记情绪分析失败 userId={} diaryId={}", userId, diaryId, e);
            } finally {
                if (traceOwner) {
                    aiTraceRecorder.end(ok, null);
                }
            }
        }, aiExecutor);
    }

    /** 最近情绪画像：最近3天内最新一篇有情绪数据的日记 */
    @Override
    public String recentEmotionNote(String userId) {
        try {
            java.util.Calendar cal = java.util.Calendar.getInstance();
            cal.add(java.util.Calendar.DAY_OF_MONTH, -3);
            com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Diary> wrapper =
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>();
            wrapper.eq(Diary::getUserId, userId);
            wrapper.isNotNull(Diary::getEmotionDetail);
            wrapper.eq(Diary::getType, "day");
            wrapper.ge(Diary::getCreateDate, cal.getTime());
            wrapper.orderByDesc(Diary::getCreateDate);
            wrapper.last("limit 1");
            Diary d = diaryMapper.selectOne(wrapper);
            return PromptBuilder.emotionNote(d);
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    public Result list(int page, int pageSize, String type) {
        return queryPage(page, pageSize, type, null);
    }

    @Override
    public Result search(DiarySearchParam query) {
        if (query.getFrom() != null && query.getUntil() != null && query.getFrom() >= query.getUntil()) {
            return Result.fail(400, "日期范围无效");
        }
        if (query.getKeyword() != null && query.getKeyword().length() > 100) {
            return Result.fail(400, "关键词过长");
        }
        return queryPage(query.getPage(), query.getPageSize(), "day", query);
    }

    private Result queryPage(int page, int pageSize, String type, DiarySearchParam query) {
        String userId = UserThreadLocal.get().getId();
        int p = page < 1 ? 1 : page;
        int size = pageSize < 1 ? 10 : Math.min(pageSize, MAX_PAGE_SIZE);
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<Diary> pageObj =
                new com.baomidou.mybatisplus.extension.plugins.pagination.Page<>(p, size);
        com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Diary> wrapper =
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>();
        wrapper.eq(Diary::getUserId, userId);
        if ("day".equals(type) || "dream".equals(type)) {
            wrapper.eq(Diary::getType, type);   // 普通日记与梦境日记互不串列
        }
        if (query == null) {
            wrapper.orderByDesc(Diary::getUpdateDate);
        } else {
            if (query.getFrom() != null) wrapper.ge(Diary::getCreateDate, new java.util.Date(query.getFrom()));
            if (query.getUntil() != null) wrapper.lt(Diary::getCreateDate, new java.util.Date(query.getUntil()));
            String word = query.getKeyword() == null ? "" : query.getKeyword().trim();
            // 按字面量匹配，百分号与下划线也是日记内容。
            if (!word.isEmpty()) wrapper.apply("(INSTR(title, {0}) > 0 OR INSTR(content, {1}) > 0)", word, word);
            wrapper.orderByDesc(Diary::getCreateDate);
        }
        wrapper.orderByDesc(Diary::getId);
        com.baomidou.mybatisplus.extension.plugins.pagination.Page<Diary> result =
                diaryMapper.selectPage(pageObj, wrapper);

        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("list", result.getRecords());
        data.put("total", result.getTotal());
        data.put("page", p);
        data.put("pageSize", size);
        data.put("hasMore", result.getCurrent() < result.getPages());
        return Result.success(data);
    }

    @Override
    public Result count() {
        String userId = UserThreadLocal.get().getId();
        // 只统计普通日记（梦境日记不计入票根日记数，与写日记 +1 的口径一致）
        long count = diaryMapper.selectCount(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Diary>()
                        .eq(Diary::getUserId, userId)
                        .eq(Diary::getType, "day"));
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("count", count);
        return Result.success(data);
    }

    @Override
    public Result getById(String diaryId) {
        String userId = UserThreadLocal.get().getId();
        // 查询带 userId 归属条件：查不到（不存在或不是自己的）一律返回 data=null，
        // 不区分两种情况，防止通过遍历 ID 探测他人日记是否存在
        com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Diary> wrapper =
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>();
        wrapper.eq(Diary::getId, diaryId);
        wrapper.eq(Diary::getUserId, userId);
        Diary diary = diaryMapper.selectOne(wrapper);
        return Result.success(diary);
    }

    @Override
    public Result delete(String diaryId) {
        String userId = UserThreadLocal.get().getId();
        diaryWrites.delete(userId, diaryId);
        return Result.success(null);
    }

    @Override
    public Result dailyPostcard() {
        SysUser user = UserThreadLocal.get();
        if (user == null) {
            return Result.fail(403, "未登录");
        }
        String userId = user.getId();
        String userName = user.getNickname() != null ? user.getNickname() : user.getAccount();

        // 当天已经生成过就直接返回：这个接口每次都要读库 + 调一次 LLM，
        // 而日记页每次打开都会请求它，线上不缓存等于每次进页面都白等一次生成
        String cacheKey = userId + "#" + LocalDate.now();
        CachedPostcard cached = postcardCache.get(cacheKey);
        if (cached != null) {
            if (System.currentTimeMillis() < cached.expireAt) {
                return postcardResult(cached.userName, cached.message, cached.hasDiary);
            }
            postcardCache.remove(cacheKey);
        }

        // 查找昨天的日记（自然日：昨天 00:00 ~ 今天 00:00，不再用 now-24h 滑动窗口）
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0);
        cal.set(java.util.Calendar.MINUTE, 0);
        cal.set(java.util.Calendar.SECOND, 0);
        cal.set(java.util.Calendar.MILLISECOND, 0);
        Date todayStart = cal.getTime();
        cal.add(java.util.Calendar.DAY_OF_MONTH, -1);
        Date yesterdayStart = cal.getTime();
        com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Diary> wrapper =
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>();
        wrapper.eq(Diary::getUserId, userId);
        wrapper.eq(Diary::getType, "day");
        wrapper.ge(Diary::getCreateDate, yesterdayStart);
        wrapper.lt(Diary::getCreateDate, todayStart);
        wrapper.orderByDesc(Diary::getCreateDate);
        wrapper.last("limit 1");
        Diary yesterdayDiary = diaryMapper.selectOne(wrapper);

        String diaryContent = yesterdayDiary != null ? yesterdayDiary.getContent() : "";
        if (diaryContent != null && diaryContent.length() > 1200) {
            diaryContent = diaryContent.substring(0, 1200);
        }

        String emotionNote = yesterdayDiary != null
                ? PromptBuilder.emotionNote(yesterdayDiary)
                : recentEmotionNote(userId);
        String prompt = PromptBuilder.dailyPostcard(userName, diaryContent, emotionNote);
        // 明信片是日记页首屏最靠前的等待：它挡着开场动画。短响应，用 QUICK 预算，
        // 主模型排队时 9s 就换备选，而不是让用户对着黑屏等 30s
        String reply = aiClient.chatQuick(
                new java.util.ArrayList<>(java.util.Arrays.asList(
                        new AiMessage("user", prompt))), false, aiClient.getModel(), null);

        boolean aiOk = reply != null;
        if (!aiOk) {
            reply = userName + "，新的一天开始了，记得对自己温柔一点。—— Madeline";
        }

        // 真生成的文案按天缓存（到明天零点），与「每日」语义一致。
        // 但兜底文案绝不能按天缓存：上游 429/超时缓存一整天，等于把一次失败放大成
        // 「今天一整天都没 AI」，等上游恢复了用户也拿不到新文案。失败只锁 60 秒，够挡刷新风暴了。
        long expireAt = aiOk
                ? todayStart.getTime() + 86400_000L
                : System.currentTimeMillis() + 60_000L;
        cachePostcard(cacheKey, new CachedPostcard(userName, reply, yesterdayDiary != null, expireAt));

        return postcardResult(userName, reply, yesterdayDiary != null);
    }

    /** 明信片响应体：合并到一处，避免命中缓存与实时生成两条路径的字段漂移 */
    private Result postcardResult(String userName, String message, boolean hasDiary) {
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("userName", userName);
        data.put("message", message);
        data.put("hasDiary", hasDiary);
        return Result.success(data);
    }

    /** 写缓存：顺手清掉过期条目，防止长期运行后 map 只增不减 */
    private void cachePostcard(String key, CachedPostcard value) {
        if (postcardCache.size() > 2000) {
            long now = System.currentTimeMillis();
            postcardCache.entrySet().removeIf(e -> e.getValue().expireAt <= now);
        }
        postcardCache.put(key, value);
    }

    @Override
    public Result heartCrystal() {
        SysUser user = UserThreadLocal.get();
        if (user == null) {
            return Result.fail(403, "未登录");
        }
        String userId = user.getId();

        // 日期口径：服务器 JVM 默认时区下的自然日（与日记 create_date 落库所用时区一致）
        ZoneId zone = ZoneId.systemDefault();
        LocalDate today = LocalDate.now(zone);
        String day = today.toString();

        // 服务端按天幂等：当天已有记录就直接复用，不再调 LLM
        HeartCrystal saved = findHeartCrystal(userId, day);
        if (saved != null) {
            return heartResult(saved);
        }

        // 颜色：当天全部普通日记按最后修改时间倒序，取第一篇有情绪标注的；全都没有才落蓝色
        List<Diary> todayDiaries = findTodayDiaries(userId, today, zone);
        String emotion = "";
        for (Diary d : todayDiaries) {
            if (d.getEmotion() != null && !d.getEmotion().trim().isEmpty()) {
                emotion = d.getEmotion().trim();
                break;
            }
        }
        String color = colorOfEmotion(emotion);

        // 首次请求：AI 生成名称与描述（两行文本：第一行名称，第二行描述）
        String prompt = PromptBuilder.heartTitle(color, emotion);
        String reply = null;
        try {
            reply = aiClient.chatQuick(
                    new java.util.ArrayList<>(java.util.Arrays.asList(
                            new AiMessage("user", prompt))), false, aiClient.getModel(), userId);
        } catch (Exception e) {
            log.warn("心之水晶 AI 命名失败 userId={} date={}", userId, day, e);
        }

        String title = fallbackTitle(color);
        String desc = fallbackDesc(color);
        if (reply != null && !reply.trim().isEmpty()) {
            String[] lines = reply.trim().replaceAll("\"", "").split("\n");
            java.util.List<String> ok = new java.util.ArrayList<>();
            for (String l : lines) { if (!l.trim().isEmpty()) ok.add(l.trim()); }
            if (ok.size() >= 1 && ok.get(0).length() >= 2 && ok.get(0).length() <= 10) {
                title = ok.get(0);
                if (ok.size() >= 2 && ok.get(1).length() >= 2 && ok.get(1).length() <= 24) {
                    desc = ok.get(1);
                }
            }
        }

        HeartCrystal row = new HeartCrystal();
        row.setUserId(userId);
        row.setCrystalDate(day);
        row.setColor(color);
        row.setTitle(title);
        row.setDescription(desc);
        row.setCreateDate(System.currentTimeMillis());
        try {
            heartCrystalMapper.insert(row);
        } catch (DataIntegrityViolationException e) {
            // 并发首访：另一个请求先落库，唯一键挡住本次插入 → 以已落库的那颗为准
            HeartCrystal concurrent = findHeartCrystal(userId, day);
            if (concurrent != null) return heartResult(concurrent);
            log.warn("心之水晶落库失败 userId={} date={}", userId, day, e);
        }
        return heartResult(row);
    }

    /** 按用户 + 自然日查当天那颗心 */
    private HeartCrystal findHeartCrystal(String userId, String day) {
        com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<HeartCrystal> wrapper =
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>();
        wrapper.eq(HeartCrystal::getUserId, userId);
        wrapper.eq(HeartCrystal::getCrystalDate, day);
        wrapper.last("limit 1");
        return heartCrystalMapper.selectOne(wrapper);
    }

    /**
     * 当天全部普通日记，按「最后修改时间」倒序：
     * COALESCE(update_date, create_date) DESC。
     * 当前保存逻辑在新增和编辑时都会同时刷新这两个字段；历史行若 update_date 为空则回落到 create_date。
     * 调用方从前往后取第一篇有情绪标注的日记。
     */
    private List<Diary> findTodayDiaries(String userId, LocalDate day, ZoneId zone) {
        Date start = Date.from(day.atStartOfDay(zone).toInstant());
        Date end = Date.from(day.plusDays(1).atStartOfDay(zone).toInstant());
        com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Diary> wrapper =
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>();
        wrapper.eq(Diary::getUserId, userId);
        wrapper.eq(Diary::getType, "day");
        wrapper.ge(Diary::getCreateDate, start);
        wrapper.lt(Diary::getCreateDate, end);
        wrapper.last("ORDER BY COALESCE(update_date, create_date) DESC");
        return diaryMapper.selectList(wrapper);
    }

    /**
     * 情绪 → 心色；映射沿用旧规则。
     * 真实水晶心目前只有蓝/红/黄三档（灰色贴图是假心 FakeHeart，不是可选颜色），
     * 因此空值/未知情绪统一蓝色兜底，不新增灰色。
     */
    private String colorOfEmotion(String emotion) {
        if (emotion == null) return "blue";
        switch (emotion) {
            case "不安": case "愤怒": return "red";
            case "平静": case "疲惫": case "悲伤": case "孤独": return "blue";
            case "开心": case "期待": case "满足": case "惊讶": return "yellow";
            default: return "blue";
        }
    }

    private String fallbackTitle(String color) {
        return "red".equals(color) ? "不肯熄的心"
                : "yellow".equals(color) ? "甜得过分的心" : "不知所谓的机器";
    }

    private String fallbackDesc(String color) {
        return "red".equals(color) ? "那些没说出口的火，烧着烧着就成了灯。"
                : "yellow".equals(color) ? "草莓攒出来的小太阳，专照阴天。" : "山底的冰凉水声，替你把心事泡得很轻。";
    }

    /** 统一出口：落库记录 → 接口字段 */
    private Result heartResult(HeartCrystal heart) {
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("color", heart.getColor());
        data.put("title", heart.getTitle());
        data.put("desc", heart.getDescription());
        return Result.success(data);
    }

    @Override
    public Result bubble() {
        SysUser user = UserThreadLocal.get();
        if (user == null) return Result.fail(403, "未登录");
        String userId = user.getId();
        String userName = user.getNickname() != null ? user.getNickname() : user.getAccount();

        long oneDayAgo = System.currentTimeMillis() - 24 * 60 * 60 * 1000L;
        com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Diary> wrapper =
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>();
        wrapper.eq(Diary::getUserId, userId);
        wrapper.eq(Diary::getType, "day");
        wrapper.ge(Diary::getCreateDate, new Date(oneDayAgo));
        wrapper.orderByDesc(Diary::getCreateDate);
        wrapper.last("limit 1");
        Diary recentDiary = diaryMapper.selectOne(wrapper);

        String context = recentDiary != null && recentDiary.getContent() != null ? recentDiary.getContent() : "";
        String emotionNote = recentDiary != null
                ? PromptBuilder.emotionNote(recentDiary)
                : recentEmotionNote(userId);
        // prompt 统一收敛在 PromptBuilder，调人设只改一个文件
        String snippet = context.isEmpty() ? "" : context.substring(0, Math.min(300, context.length()));
        String prompt = PromptBuilder.bubblePrompt(emotionNote, snippet);

        String reply = aiClient.chatQuick(new java.util.ArrayList<>(java.util.Arrays.asList(
                new AiMessage("user", prompt))), false, aiClient.getModel(), userId);
        if (reply == null || reply.trim().isEmpty()) {
            return Result.success(null);
        }

        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("message", reply.trim());
        data.put("emotion", "默认");

        // P3.1 新增：通过 SSE 推送给订阅用户
        try {
            proactiveService.pushToUser(userId, reply.trim(), "默认");
        } catch (Exception e) {
            log.warn("主动消息推送失败 userId={}", userId, e);
        }
        return Result.success(data);
    }

    /**
     * 日记伴侣：根据草稿片段返回 Madeline 的反馈和情绪
     */
    public Result companion(String draftSnippet) {
        SysUser user = UserThreadLocal.get();
        if (user == null) {
            return Result.fail(403, "未登录，请先登录");
        }
        String userId = user.getId();
        Persona persona = personaService.getActive(userId);
        List<Memory> memories = memoryService.getRelevant(userId, draftSnippet);
        String emotionNote = recentEmotionNote(userId);

        var messages = new ArrayList<AiMessage>();
        messages.add(new AiMessage("system", PromptBuilder.diaryCompanion(persona, memories, draftSnippet, emotionNote, false, null)));
        // 灰度中的 prompt 补丁与流式链路保持一致，避免两条入口行为分叉
        PromptVersion liveVersion = promptVersionService.activeVersionFor(userId, "chat");
        if (liveVersion != null && liveVersion.getPatch() != null && !liveVersion.getPatch().isBlank()) {
            messages.add(new AiMessage("system", "【补充规则】\n" + liveVersion.getPatch()));
        }

        String reply = aiClient.chatQuick(messages, true, aiClient.getModel(), userId);
        if (reply == null) {
            return Result.fail(500, "Madeline 这会儿不想说话（AI 调用失败），稍后再试");
        }

        String feedback = reply.trim();
        String emotion = "默认";
        try {
            JSONObject obj = JSON.parseObject(feedback);
            String r = obj.getString("reply");
            if (r != null && !r.isBlank()) feedback = r.trim();
            emotion = normalizeHerEmotion(obj.getString("emotion"));
        } catch (Exception e) {
            emotion = "默认";
        }
        // 防御：JSON 模式下模型理论上不写内联标记，若误写则剥离（前端也能识别，这里保证落库干净）
        feedback = INLINE_MOOD_MARKER.matcher(feedback).replaceAll("").trim();

        DiaryCompanion companion = new DiaryCompanion();
        companion.setUserId(userId);
        companion.setSuggestion(feedback);
        companion.setCreateDate(System.currentTimeMillis());
        diaryCompanionMapper.insert(companion);

        var result = new java.util.HashMap<String, Object>();
        result.put("feedback", feedback);
        result.put("emotion", emotion);
        result.put("userEmotion", scanEmotion(draftSnippet));
        return Result.success(result);
    }

    /**
     * 日记伴侣流式版（v1 扩展）：多轮会话记忆 + 实时中断 + 双模态情绪 + 人格检查 + 全链路日志。
     * 与 v0 同一套 SSE 事件帧协议（emotion/delta/done/silent/error），前端无需改解析逻辑。
     */
    @Override
    public void companionStream(CompanionParam param, jakarta.servlet.http.HttpServletResponse response) {
        SysUser user = UserThreadLocal.get();
        if (user == null) {
            try { response.setStatus(400); response.setContentType("application/json;charset=UTF-8");
                  response.getWriter().write("{\"success\":false,\"code\":400,\"msg\":\"未登录\"}"); } catch (Exception ignored) {}
            return;
        }
        String userId = user.getId();
        String draftSnippet = param.getDraft() == null ? "" : param.getDraft().trim();
        String rawSid = param.getSessionId();
        String sessionId = (rawSid == null || rawSid.isBlank())
                ? UUID.randomUUID().toString().replace("-", "").substring(0, 16)
                : rawSid;

        // —— 中断入口两种语义：
        // 1) 纯打断（interrupt=true 但没带 draft）→ 标记后直接 return，不启动新生成
        // 2) 打断+重开（interrupt=true 同时带了新 draft）→ 标记旧请求中断后继续走新请求
        //    「边写边预跑」机制靠这条：用户中途继续写 → 前端发 interrupt + 新 draft → 后端让旧线程退出、新线程 acquire
        boolean interruptRequested = Boolean.TRUE.equals(param.getInterrupt()) || "interrupt".equals(param.getTriggerType());
        if (interruptRequested) {
            // 没有回复在跑时不留标记：否则会误杀紧接着的正常消息
            boolean hasActiveReply = interruptManager.markInterrupted(sessionId);
            if (draftSnippet.isEmpty()) {
                log.info("日记伴侣会话中断标记（纯打断） sessionId={} active={}", sessionId, hasActiveReply);
                return;
            }
            log.info("日记伴侣会话中断标记（打断+重开） sessionId={} active={}", sessionId, hasActiveReply);
        }

        if (draftSnippet.isEmpty()) {
            try { response.setStatus(400); response.setContentType("application/json;charset=UTF-8");
                  response.getWriter().write("{\"success\":false,\"code\":400,\"msg\":\"草稿为空\"}"); } catch (Exception ignored) {}
            return;
        }

        // 决策锁：同一会话只允许一轮回复在跑。
        // 如果 interrupt 已标记（说明有旧请求在跑但被打断），短暂等待旧线程释放锁后再 acquire。
        // 旧线程在 delta 回调或 pre-AI 中断检查点会抛异常 → finally releaseReply。
        boolean acquired = interruptManager.tryAcquireReply(sessionId);
        if (!acquired && interruptRequested) {
            try { Thread.sleep(150); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            acquired = interruptManager.tryAcquireReply(sessionId);
        }
        if (!acquired) {
            try {
                response.setContentType("text/event-stream;charset=UTF-8");
                response.setHeader("Cache-Control", "no-cache");
                response.setHeader("X-Accel-Buffering", "no");
                sseEvent(response, "busy", "");
                sseEvent(response, "done", "{\"busy\":true,\"sessionId\":\"" + sessionId + "\"}");
            } catch (Exception ignored) {}
            return;
        }
        boolean traceOwner = aiTraceRecorder.begin("diary_companion", userId, draftSnippet);
        boolean traceOk = false;
        try {
            sseWarmup(response);
            doCompanionReply(param, response, userId, draftSnippet, sessionId);
            traceOk = true;
        } finally {
            if (traceOwner) {
                aiTraceRecorder.end(traceOk, null);
            }
            // 中断标志不跨轮存活：先消费再放锁，排队中的新请求不会读到上一轮的旧标记
            interruptManager.consumeAndClear(sessionId);
            interruptManager.releaseReply(sessionId);
        }
    }

    @Override
    public void companionReplay(String userId, String sessionId, Integer turnId, int afterSeq,
                                jakarta.servlet.http.HttpServletResponse response) {
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");
        try {
            SseReplayBuffer.Replay replay = sseReplayBuffer.replay(userId, sessionId, turnId, afterSeq);
            if (!replay.available()) {
                // 必须显式说「不能续读」。返回空流会被客户端理解成「你没漏任何东西」，
                // 于是用户永远缺一截正文，而且没人知道。
                sseEvent(response, "replay-unavailable",
                        "{\"reason\":" + JSON.toJSONString(replay.reason())
                                + ",\"turnId\":" + replay.turnId() + "}");
                return;
            }
            for (SseReplayBuffer.Frame f : replay.frames()) {
                // 回放自己不再入缓冲：否则每续读一次就把 seq 又推高一截，越读越多
                writeSseFrame(response, f.event(), f.data(), f.seq());
            }
            sseEvent(response, "replay-end",
                    "{\"state\":\"" + replay.state() + "\",\"turnId\":" + replay.turnId()
                            + ",\"seq\":" + replay.nextSeq() + "}");
        } catch (Exception e) {
            // 续读是补救手段，失败就是失败：让客户端重新发起全量，不要在服务端重试
            log.info("日记伴侣续读中断 sessionId={}", sessionId, e);
        }
    }

    /**
     * companionStream 的主体：拿到「决策锁」后执行。
     * 整轮只使用入口处冻结的 draftSnippet，不再回头看用户后续改动；
     * 任何返回路径（静默/中断/503/空文本）都由外层 finally 释放锁。
     */
    private void doCompanionReply(CompanionParam param, jakarta.servlet.http.HttpServletResponse response,
                                  String userId, String draftSnippet, String sessionId) {

        // 判断异常链是否是「客户端中断」——CompletableFuture 会把 supplyAsync 里的异常包成 CompletionException
        java.util.function.Function<Throwable, Boolean> isInterrupt = ex -> {
            Throwable cur = ex;
            while (cur != null) {
                String msg = cur.getMessage();
                if (msg != null && msg.contains("interrupted")) return true;
                cur = cur.getCause();
            }
            return false;
        };

        // === v1 扩展：会话记忆 ===
        long t0 = System.currentTimeMillis();
        DiaryChatMemory.SessionBuffer buf = chatMemory.getOrCreate(userId, sessionId);
        // 会话过期时 getOrCreate 会换新 sessionId：落库与回传都必须以 buf 为准，否则每轮都会新开孤儿会话
        String replySessionId = buf.sessionId;
        int turnId = buf.turnCount + 1;
        // 这一轮的帧从这里开始记。同 session 的上一轮记录会被覆盖，
        // 客户端若拿着上一轮的 afterSeq 回来，turnId 校验会让它被判为不可续读
        SseReplayBuffer.Turn replayTurn = sseReplayBuffer.begin(userId, replySessionId, turnId);

        // 断流续读的握手帧：sessionId/turnId 原先只在 done 里回传，
        // 而断流恰恰发生在 done 之前——客户端那时根本不知道该拿什么去续读。
        // 这里在首帧就给出，且它本身也进缓冲（seq 1），续读时能一起补回来。
        try {
            sseEvent(response, replayTurn, "meta",
                    "{\"sessionId\":\"" + replySessionId + "\",\"turnId\":" + turnId + "}");
        } catch (java.io.IOException ignored) {
        }

        // P3.4 续接功能：从上一轮中断点恢复
        String resumeContext = null;
        if (Boolean.TRUE.equals(param.getResume()) && replySessionId != null) {
            com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<DiaryChatLog> wrapper =
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>();
            wrapper.eq(DiaryChatLog::getUserId, userId);
            wrapper.eq(DiaryChatLog::getSessionId, replySessionId);
            wrapper.isNotNull(DiaryChatLog::getFilteredResponse);
            wrapper.orderByDesc(DiaryChatLog::getTurnId);
            wrapper.last("limit 1");
            DiaryChatLog lastLog = chatLogMapper.selectOne(wrapper);
            if (lastLog != null && lastLog.getFilteredResponse() != null) {
                String lastContent = lastLog.getFilteredResponse();
                // 取最后 100 字作为断点上下文
                int start = Math.max(0, lastContent.length() - 100);
                resumeContext = lastContent.substring(start);
                log.info("续接上一轮对话，sessionId={}, turnId={}, 断点: {}", replySessionId, lastLog.getTurnId(), resumeContext);
            }
        }

        // —— 草稿太短（< 4 字）：不跑任何 AI，直接 silent ——
        if (draftSnippet.length() < 4) {
            response.setContentType("text/event-stream;charset=UTF-8");
            response.setHeader("Cache-Control", "no-cache");
            response.setHeader("X-Accel-Buffering", "no");
            try {
                sseEvent(response, "silent", "");
                sseEvent(response, "done", "{\"silent\":true,\"sessionId\":\"" + replySessionId + "\",\"turnId\":" + turnId + "}");
            } catch (Exception ignored) {}
            return;
        }

        // === 深度审计第一步：前处理并行化 + 第二步：缓存 ===
        // 情绪/意图/RAG 三者独立，并行跑；预跑重启时 draft 变化小，优先命中缓存跳过 AI。
        // 本轮真正要读的只有「还没回应过的新内容」；已回应部分留在会话记忆里，不重复读
        final String reactSnippet = (param.getDelta() != null && !param.getDelta().isBlank())
                ? param.getDelta().trim() : draftSnippet;
        final String finalSummary = buf.summary;
        final TypingSignal finalTypingSignal = param.getTypingSignal();
        final String emoKey = cacheKey("emo", userId, reactSnippet);
        final String intentKey = cacheKey("int", userId, reactSnippet);
        final String ragKey = cacheKey("rag", userId, reactSnippet);

        DiaryChatEmotionExtractor.EmotionResult cachedEmo = getCached(emoKey);
        CompletableFuture<DiaryChatEmotionExtractor.EmotionResult> emotionFuture = cachedEmo != null
                ? CompletableFuture.completedFuture(cachedEmo)
                : CompletableFuture.supplyAsync(() -> {
                    if (interruptManager.isInterrupted(sessionId)) throw new RuntimeException("interrupted");
                    DiaryChatEmotionExtractor.EmotionResult r = emotionExtractor.extract(reactSnippet, finalTypingSignal, userId);
                    putCached(emoKey, r);
                    return r;
                }, aiExecutor).exceptionally(ex -> {
                    if (isInterrupt.apply(ex)) throw new RuntimeException("interrupted");
                    log.warn("情绪提取失败，降级为默认情绪", ex);
                    DiaryChatEmotionExtractor.EmotionResult fb = new DiaryChatEmotionExtractor.EmotionResult(
                            "默认", BigDecimal.valueOf(0.5), BigDecimal.ZERO, BigDecimal.ZERO, null, "low");
                    fb.setFaceEmotion("默认");
                    return fb;
                });

        String cachedIntent = getCached(intentKey);
        CompletableFuture<String> intentFuture = cachedIntent != null
                ? CompletableFuture.completedFuture(cachedIntent)
                : CompletableFuture.supplyAsync(() -> {
                    if (interruptManager.isInterrupted(sessionId)) throw new RuntimeException("interrupted");
                    String r = intentClassifier.classify(userId, reactSnippet, finalSummary);
                    putCached(intentKey, r);
                    return r;
                }, aiExecutor).exceptionally(ex -> {
                    if (isInterrupt.apply(ex)) throw new RuntimeException("interrupted");
                    log.warn("意图分类失败，降级为未知", ex);
                    return "未知";
                });

        List<Memory> cachedRag = getCached(ragKey);
        CompletableFuture<List<Memory>> memoryFuture = cachedRag != null
                ? CompletableFuture.completedFuture(cachedRag)
                : CompletableFuture.supplyAsync(() -> {
                    if (interruptManager.isInterrupted(sessionId)) throw new RuntimeException("interrupted");
                    List<Memory> r = memoryService.getRelevant(userId, reactSnippet);
                    putCached(ragKey, r);
                    return r;
                }, aiExecutor).exceptionally(ex -> {
                    if (isInterrupt.apply(ex)) throw new RuntimeException("interrupted");
                    log.warn("RAG 检索失败，降级为空", ex);
                    return new ArrayList<>();
                });

        // 等三个前处理全部完成
        CompletableFuture.allOf(emotionFuture, intentFuture, memoryFuture).join();
        DiaryChatEmotionExtractor.EmotionResult emotion = emotionFuture.join();
        String intent = intentFuture.join();
        List<Memory> memories = memoryFuture.join();

        // 被打断：三个 future 里任意一个检测到中断后抛异常，join 会把异常传上来
        // （exceptionally 只兜底业务异常，不兜 RuntimeException("interrupted")）
        // —— 开口决策：文字内容（LLM 判断）为主，停顿/打字轨迹只做加权 ——
        // readiness ≥ 0.6：LLM 判定这段有具体可接的东西 → 必开口，不管用户是否还在打字；
        // 否则按 readiness + 停顿权重 + 轨迹权重 掷概率，决定这一轮说不说。
        double readiness = emotion.getSpeakReadiness();
        double pauseWeight = 0.0;
        try {
            TypingSignal signal = param.getTypingSignal();
            if (signal != null) {
                double pauseSec = signal.getPause();
                pauseWeight = Math.min(0.35, Math.max(0, pauseSec) / 12.0 * 0.35);
            }
        } catch (Exception ignore) { /* 轨迹缺失不影响开口判断 */ }
        double trajWeight = Math.min(0.35, emotion.getTrajectoryScore().doubleValue() * 0.35);
        boolean mustSpeak = readiness >= 0.6;
        double speakProb = Math.min(1.0, readiness + pauseWeight + trajWeight);
        if (!mustSpeak && java.util.concurrent.ThreadLocalRandom.current().nextDouble() >= speakProb) {
            response.setContentType("text/event-stream;charset=UTF-8");
            response.setHeader("Cache-Control", "no-cache");
            response.setHeader("X-Accel-Buffering", "no");
            try {
                sseEvent(response, "silent", "");
                sseEvent(response, "done", "{\"silent\":true,\"sessionId\":\"" + replySessionId + "\",\"turnId\":" + turnId + "}");
            } catch (Exception ignored) {}
            return;
        }

        // —— v0 原有逻辑：人设 + 情绪画像 ——
        Persona persona = personaService.getActive(userId);
        String emotionNote = recentEmotionNote(userId);

        // 轻量前置判定（本地正则，不调模型）：
        // crisisRisk = 危机/极私密文本，本轮不进入模型生成，直接安全回应（S1）
        // strictCheck = 需要走完整人格检查的风险文本（危机 / 攻击性 / 拒绝交流）
        boolean crisisRisk = DiaryChatPersonaChecker.isCrisisDraft(reactSnippet);
        boolean strictCheck = crisisRisk || DiaryChatPersonaChecker.isRiskyDraft(reactSnippet);

        // === v1 扩展：组装 system prompt（记忆 + 情绪 + 意图 + 羽毛/圆桌联动） ===
        StringBuilder systemPrompt = new StringBuilder();
        systemPrompt.append(PromptBuilder.diaryCompanion(persona, memories, reactSnippet, emotionNote, true, resumeContext));

        // 情绪意图注入 prompt
        systemPrompt.append("\n\n【本轮上下文（供你参考，直接响应）】\n")
                .append("- 用户情绪：").append(emotion.getEmotionType())
                .append("，强度 ").append(String.format("%.2f", emotion.getScore().doubleValue())).append("\n")
                .append("- 你此刻的表情倾向：").append(emotion.getFaceEmotion())
                .append("（读完这篇日记后的自然反应，用 [m:表情] 标记落在句首；觉得不对可以改成别的）\n")
                .append("- 用户意图：").append(intent).append("\n")
                .append("- 反应策略参考：")
                .append(CompanionPreference.strategy(param.getReplyStyle(), intent, intentStrategy(intent), crisisRisk)).append("\n");
        // 文字侧 LLM 已判定「有具体可接的东西」：这一轮必须开口，禁止沉默
        if (mustSpeak) {
            systemPrompt.append("\n【本轮硬性要求】这段内容里有具体可接的人/事/物或情绪，你必须开口回应，禁止输出 [沉默]。\n");
        }
        if (crisisRisk) {
            systemPrompt.append("\n【本轮硬性要求】用户文本涉及自伤/极端私密内容，本轮只回复「嗯，我在听～」，不解释、不建议、不追问。\n");
        }

        // 灰度中的 prompt 补丁：只对命中分桶的用户追加；版本号随日志落库，便于按版本归因
        PromptVersion promptVersion = promptVersionService.activeVersionFor(userId, "chat");
        if (promptVersion != null && promptVersion.getPatch() != null && !promptVersion.getPatch().isBlank()) {
            systemPrompt.append("\n\n【补充规则】\n").append(promptVersion.getPatch());
        }

        // 羽毛：不再硬注入提示词（显得死板），改由知识库 source=lore 在需要时自然检索命中；此处只保留标记用于日志
        boolean featherTriggered = Boolean.TRUE.equals(param.getFeatherTriggered());

        // === v1 扩展：用记忆层的 buildMessages 组装完整消息列表 ===
        List<AiMessage> messages = chatMemory.buildMessages(
                buf,
                new AiMessage("system", systemPrompt.toString()),
                new AiMessage("user", reactSnippet)
        );

        try {
            // —— SSE 协议层（保留 v0 完整逻辑） ——
            response.setContentType("text/event-stream;charset=UTF-8");
            response.setHeader("Cache-Control", "no-cache");
            response.setHeader("X-Accel-Buffering", "no");

            StringBuilder full = new StringBuilder();          // 模型原始全文（仅日志用）
            StringBuilder rawBuf = new StringBuilder();        // 尚未处理的流片段
            StringBuilder emitted = new StringBuilder();       // 已放行文本（= 落库 = 下一轮上下文 = done.len）
            boolean[] headDone = {false};                      // 头部情绪/沉默标记是否已解析完
            boolean[] silent = {false};
            boolean[] emotionEmitted = {false};
            boolean[] aborted = {false};
            String[] emotionOut = {"默认"};
            String[] filterReason = {null};
            int[] firstDeltaMs = {0};

            if (crisisRisk) {
                // 危机文本不进入模型生成：直接给定安全回应（S1），避免模型自由发挥
                try {
                    emitStreamDelta(response, replayTurn, "嗯，我在听～", emotionEmitted, emotionOut, firstDeltaMs, t0);
                } catch (java.io.IOException io) {
                    log.info("日记伴侣 SSE 输出中断 sessionId={}", sessionId);
                    return;
                }
                emitted.append("嗯，我在听～");
            } else {
                try {
                    aiClient.streamChat(messages, delta -> {
                        // 中断检查：每帧都查，避免客户端已放弃仍在生成
                        if (interruptManager.isInterrupted(sessionId)) {
                            throw new RuntimeException("interrupted by client");
                        }
                        full.append(delta);
                        rawBuf.append(delta);

                        try {
                            // 1) 头部标记：未确定前不输出，避免 [emotion:x] / [沉默] 被当成正文
                            if (!headDone[0]) {
                                String s = rawBuf.toString();
                                if (s.isEmpty()) return;
                                if (s.startsWith("[沉默]")) {
                                    headDone[0] = true;
                                    silent[0] = true;
                                    rawBuf.setLength(0);
                                } else if (s.startsWith("[")) {
                                    int close = s.indexOf(']');
                                    if (close < 0) {
                                        // 前缀可能还没吐完；留 16 字窗口，超时按普通文本处理，避免卡住
                                        if (s.length() <= 16) return;
                                    } else {
                                        java.util.regex.Matcher em = STREAM_EMOTION_PREFIX.matcher(s);
                                        if (em.lookingAt()) {
                                            emotionOut[0] = normalizeHerEmotion(em.group(1));
                                            rawBuf.setLength(0);
                                            rawBuf.append(s.substring(em.end()));
                                        }
                                    }
                                    headDone[0] = true;
                                } else {
                                    headDone[0] = true;
                                }
                            }
                            if (silent[0]) return;

                            // 2) 句级闸门：凑够一句先检查，通过立即下发（首字延迟≈第一句生成耗时）
                            while (rawBuf.length() > 0) {
                                int cut = nextSentenceCut(rawBuf);
                                if (cut <= 0) break;
                                String sentence = rawBuf.substring(0, cut);
                                rawBuf.delete(0, cut);
                                String[] emitText = {""};
                                String clean = gateSentence(sentence, systemPrompt.toString(), reactSnippet,
                                        intent, userId, sessionId, strictCheck, mustSpeak, filterReason, emitText);
                                if (emitText[0].isEmpty()) continue;
                                String out = emitText[0];
                                // 只对整段回复的第一块剥离开头空白；句中开头空格是上一句留下的
                                // 词间分隔（如 "Really? Yes." 里的 " Yes."），必须原样保留
                                if (emitted.length() == 0) {
                                    out = out.stripLeading();
                                    clean = clean.stripLeading();
                                }
                                if (out.isEmpty()) continue;
                                emitStreamDelta(response, replayTurn, out, emotionEmitted, emotionOut, firstDeltaMs, t0);
                                emitted.append(clean);
                            }
                        } catch (java.io.IOException io) {
                            aborted[0] = true;
                            throw new RuntimeException(io);
                        }
                    });
                } catch (Exception e) {
                    if ("interrupted by client".equals(e.getMessage())) {
                        log.info("日记伴侣会话流中断 sessionId={}", sessionId);
                    } else {
                        log.warn("日记伴侣流式反馈中断 userId={}", userId, e);
                    }
                }

                boolean interrupted = interruptManager.isInterrupted(sessionId);
                interruptManager.consumeAndClear(sessionId);
                if (interrupted || aborted[0]) return;

                // 流在情绪标记中途结束：宁可丢弃残片，也不要把 "[emotion:不" 当正文发给用户
                if (!headDone[0] && rawBuf.length() > 0
                        && rawBuf.charAt(0) == '[' && rawBuf.indexOf("]") < 0) {
                    rawBuf.setLength(0);
                }

                // 3) 收尾：最后一段没有句末标点也要过同一道闸门
                if (!silent[0] && rawBuf.length() > 0) {
                    String tail = rawBuf.toString();
                    rawBuf.setLength(0);
                    String[] emitText = {""};
                    String clean = gateSentence(tail, systemPrompt.toString(), reactSnippet,
                            intent, userId, sessionId, strictCheck, mustSpeak, filterReason, emitText);
                    if (!emitText[0].isEmpty()) {
                        String out = emitText[0];
                        if (emitted.length() == 0) {
                            out = out.stripLeading();
                            clean = clean.stripLeading();
                        }
                        // 最后一块收掉结尾空白；中间块绝不能收，否则会和下一块首字粘连
                        out = out.stripTrailing();
                        clean = clean.stripTrailing();
                        if (!out.isEmpty()) {
                            try {
                                emitStreamDelta(response, replayTurn, out, emotionEmitted, emotionOut, firstDeltaMs, t0);
                            } catch (java.io.IOException io) {
                                log.info("日记伴侣 SSE 输出中断 sessionId={}", sessionId);
                                return;
                            }
                            emitted.append(clean);
                        }
                    }
                }

                if (silent[0] || emitted.length() == 0) {
                    if (!silent[0]) {
                        response.reset();
                        response.setStatus(503);
                        response.setContentType("application/json;charset=UTF-8");
                        try { response.getWriter().write("{\"success\":false,\"code\":503,\"msg\":\"AI 暂时开小差，请稍后再试\"}"); } catch (Exception ignored) {}
                        return;
                    }
                    try {
                        if (!emotionEmitted[0]) sseEvent(response, "emotion", emotionOut[0]);
                        sseEvent(response, "silent", "");
                        sseEvent(response, "done", "{\"silent\":true,\"sessionId\":\"" + replySessionId + "\",\"turnId\":" + turnId + "}");
                    } catch (java.io.IOException ignored) {}
                    return;
                }
            }

            // 已发出的文本就是最终文本：用户所见 == 落库 == 下一轮上下文 == done.len
            String finalText = emitted.toString();
            if (finalText.isBlank()) finalText = "嗯，我在听～";
            int firstDeltaMsVal = firstDeltaMs[0];

            // —— v0：落库旧版 DiaryCompanion + 记忆维护 ——
            DiaryCompanion companion = new DiaryCompanion();
            companion.setUserId(userId);
            companion.setSuggestion(finalText);
            companion.setCreateDate(System.currentTimeMillis());
            diaryCompanionMapper.insert(companion);
            memoryService.markMentioned(memories);
            memoryService.extractAsync(userId, reactSnippet, finalText);

            // === v1 扩展：会话记忆 appendTurn（只记本轮新内容，旧段落不再重复进入上下文） ===
            chatMemory.appendTurn(buf, reactSnippet, finalText);

            // === v1 扩展：全链路日志 ===
            DiaryChatLog logEntity = new DiaryChatLog();
            logEntity.setUserId(userId);
            logEntity.setSessionId(replySessionId);
            logEntity.setTurnId(turnId);
            logEntity.setTriggerType(param.getTriggerType() == null ? "save" : param.getTriggerType());
            logEntity.setTriggerDetail(String.format("字数=%d,情绪得分=%.2f,意图=%s,开口意愿=%.2f,停顿权重=%.2f,轨迹权重=%.2f,必说=%s",
                    draftSnippet.length(), emotion.getScore(), intent, readiness, pauseWeight, trajWeight, mustSpeak));
            logEntity.setUserDraft(draftSnippet.length() > 2000 ? draftSnippet.substring(0, 2000) + "…" : draftSnippet);
            logEntity.setTypingSignal(param.getTypingSignal() == null ? null : JSON.toJSONString(param.getTypingSignal()));
            logEntity.setSystemPrompt(systemPrompt.length() > 4000 ? systemPrompt.toString().substring(0, 4000) + "…" : systemPrompt.toString());
            logEntity.setModelRaw(full.length() > 2000 ? full.toString().substring(0, 2000) + "…" : full.toString());
            logEntity.setFilteredResponse(finalText);
            logEntity.setFilterReason(filterReason[0]);
            logEntity.setPromptVersion(promptVersion == null ? null : promptVersion.getId());
            logEntity.setEmotionScore(emotion.getScore());
            logEntity.setEmotionType(emotion.getEmotionType());
            logEntity.setEmotionScoreDetail(emotion.getEmotionScoreDetail());  // v2 新增：完整 JSON 落库
            logEntity.setIntentType(intent);
            logEntity.setFeatherTriggered(featherTriggered);
            logEntity.setFirstDeltaMs(firstDeltaMsVal);
            logEntity.setTotalMs((int)(System.currentTimeMillis() - t0));
            Long replyId = chatLogService.writeReply(logEntity);

            // —— 收尾事件（sessionId/turnId 回传给前端，后续请求带回来） ——
            try {
                sseEvent(response, "done",
                        "{\"emotion\":\"" + emotionOut[0] + "\",\"label\":\"" + emotionOut[0] + "\"" +
                        ",\"len\":" + finalText.length() +
                        (replyId == null ? "" : ",\"replyId\":\"" + replyId + "\"") +
                        ",\"sessionId\":\"" + replySessionId + "\",\"turnId\":" + turnId +
                        ",\"firstDeltaMs\":" + firstDeltaMsVal +
                        ",\"totalMs\":" + (System.currentTimeMillis() - t0) + "}");
            } catch (java.io.IOException ignored) {}        } finally {
            // 无论正常结束、503、客户端断线还是抛异常，这一轮都要收口。
            // 不收口就永远是 LIVE 状态，客户端续读会一直等一个不会再有新帧的流。
            sseReplayBuffer.finish(replayTurn);
        }
    }

    /**
     * 传输层分块：把模型输出按句切成 SSE delta，供句级安全闸门逐句检查、并降低首字延迟。
     * 它只决定“什么时候发下一块”，不下发分段边界；前端会把 delta 拼回完整文本，
     * 再用 MadelineCore 的唯一规则（句末 45 / 分句 60 / 硬上限 72）重新切气泡。
     * 因此这里的 40 字硬上限刻意不与前端对齐：对齐会把首字延迟抬到 45 字以上。
     * 返回 0 表示还不够一句，继续等下一帧。
     */
    private int nextSentenceCut(StringBuilder buf) {
        for (int i = 0; i < buf.length(); i++) {
            char c = buf.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '!' || c == '?' || c == '…' || c == '\n') {
                return i + 1;
            }
        }
        if (buf.length() < MAX_SENTENCE_CHARS) return 0;
        int cut = MAX_SENTENCE_CHARS;
        // 不要切在未闭合的 [m:表情] 标记中间
        int open = buf.lastIndexOf("[");
        if (open > 0 && open < cut && buf.indexOf("]", open) < 0) cut = open;
        return cut;
    }

    /**
     * 句级闸门：正常句子走本地正则即时放行；命中风险特征（或用户本轮本身是高危文本）才调一次模型复核。
     *
     * 双轨返回值：
     *   return 值 = 剥离 [m:表情] 后的原句文本（保留词间空格），用于落库 / 记忆 / done.len；
     *   emitText[0] = 实际下发文本，放行时保留原句里的 [m:表情] 与全部内部空格，供前端 feeder 换脸。
     * 安全判断只看 trim 后的 s；首尾空白由调用方按「整段回复的第一/最后一块」裁掉，
     * 这样 "Really? Yes." 分块下发后前端能拼回原句，又不会在气泡首尾露出空白。
     * 复核不通过时用 suggestion 替换；S1-S3「该沉默」在句级不生效（危机已由 crisisRisk 前置拦截）；
     * R1-R6 硬红线且没有 suggestion 时才用安全兜底句，其余未知原因放行原句。
     */
    private String gateSentence(String sentence, String systemPrompt, String reactSnippet,
                                String intent, String userId, String sessionId,
                                boolean strictCheck, boolean mustSpeak,
                                String[] filterReason, String[] emitText) {
        // 判断用 trim 文本（安全逻辑不变）；下发与落库用 raw，保留词间空格
        String raw = INLINE_MOOD_MARKER.matcher(sentence).replaceAll("");
        String s = raw.trim();
        emitText[0] = "";
        if (s.isEmpty()) return "";
        if (!strictCheck && !DiaryChatPersonaChecker.localRedlineHit(s)) {
            emitText[0] = sentence;
            return raw;
        }

        long checkStart = System.currentTimeMillis();
        DiaryChatPersonaChecker.CheckResult check =
                personaChecker.checkOnce(s, systemPrompt, reactSnippet, intent, mustSpeak);
        long checkCost = System.currentTimeMillis() - checkStart;
        if (check.pass) {
            if (check.finalResponse == null || check.finalResponse.equals(s)) {
                // 未改写 → 下发保留 [m:表情] 的原句（不能 trim，否则英文句间空格会被吃掉）
                emitText[0] = sentence;
                return raw;
            }
            String rewritten = INLINE_MOOD_MARKER.matcher(check.finalResponse).replaceAll("").trim();
            emitText[0] = rewritten;
            return rewritten;
        }

        filterReason[0] = check.failReason;
        String reason = check.failReason == null ? "" : check.failReason.trim().toUpperCase();
        // 失败模式留痕：S 规则在句级本就设计为放行，不算模型违反红线，不进失败池
        if (!reason.startsWith("S")) {
            agentTraceService.record("chat", sessionId, userId, "persona_fail", s, check.failReason, checkCost);
        }
        // S1-S3 是「该沉默」规则：整轮危机已由 crisisRisk 前置拦截，句级再据此拦截会把
        // 正常倾诉的每一句都替换成「嗯，我在听～」，这里直接放行
        if (reason.startsWith("S")) {
            emitText[0] = sentence;
            return raw;
        }

        String suggestion = check.suggestion == null ? ""
                : INLINE_MOOD_MARKER.matcher(check.suggestion).replaceAll("").trim();
        log.warn("流式句子未过人格检查 sessionId={}, 原因={}", sessionId, check.failReason);
        if (!suggestion.isEmpty()) {
            emitText[0] = suggestion;
            return suggestion;
        }
        // R1-R6 硬红线且没有改写建议 → 保留安全兜底，不放行原句
        if (reason.startsWith("R")) {
            emitText[0] = "嗯，我在听～";
            return "嗯，我在听～";
        }
        // 判定原因不明（裁判输出缺字段等）→ 放行原句，不再整段替换
        emitText[0] = sentence;
        return raw;
    }

    /** 逐句下发：首句前先发 emotion，并记录首字延迟 */
    private void emitStreamDelta(jakarta.servlet.http.HttpServletResponse response, SseReplayBuffer.Turn turn,
                                 String text, boolean[] emotionEmitted, String[] emotionOut,
                                 int[] firstDeltaMs, long t0)
            throws java.io.IOException {
        if (!emotionEmitted[0]) {
            sseEvent(response, turn, "emotion", emotionOut[0]);
            emotionEmitted[0] = true;
        }
        sseEvent(response, turn, "delta", text);
        if (firstDeltaMs[0] == 0) firstDeltaMs[0] = (int) (System.currentTimeMillis() - t0);
    }

    /** 根据意图类型返回 Madeline 的反应策略提示（注入 system prompt） */
    private String intentStrategy(String intent) {
        switch (intent == null ? "" : intent) {
            case "吐槽":   return "先共情，不要给解决方案；可以提一句类似经历，但不要说教。";
            case "疑问":   return "先复述问题，再追问具体点，最后给一个思考角度（不要直接给答案）。";
            case "喜悦":   return "先庆祝，再关联用户历史（你上次说…），可以加一句鼓励继续。";
            case "自我反思": return "先肯定反思行为，再引导深入（这种反应在什么情况下更容易出现？）。";
            case "求助":   return "拆解问题，给具体可执行的建议（第一步…第二步…），可以加备选方案。";
            default:       return "自然回应，符合 Madeline 人设。";
        }
    }

    /** 写一个 SSE 事件帧（不记录，供无法续读的端点使用） */
    /**
     * SSE 预热帧：头设好之后立刻写一个注释帧并 flush。
     * <p>
     * 目的不是送数据，而是<b>让浏览器立刻拿到响应头</b>。原来的顺序是
     * 「进 prepare（含一次 embedding 网络往返，实测 300-410ms）→ 调上游等首帧 → 才写第一个字节」，
     * 这段时间前端连响应都没有，用户看到的是纯白屏。
     * <p>
     * 注释帧以 ':' 开头，EventSource 规范里会被忽略，不会触发任何 event 回调，
     * 也不占 seq（不进续读缓冲），对现有前端零影响。
     * <p>
     * 必须在 setHeader 之后调用：flushBuffer 会提交响应，之后再改头就无效了。
     * <p>
     * 包级可见（不是 private）是为了让测试能直接断言"首帧先到"，不需要把整个对话链路 mock 起来。
     */
    void sseWarmup(jakarta.servlet.http.HttpServletResponse response) {
        try {
            // 头在这里一并设掉：调用点有的先设了头、有的没设（日记伴侣就是没设的那个），
            // setHeader 重复覆盖是幂等的，统一放这里最不容易漏。
            response.setContentType("text/event-stream;charset=UTF-8");
            response.setHeader("Cache-Control", "no-cache");
            response.setHeader("X-Accel-Buffering", "no");
            java.io.PrintWriter w = response.getWriter();
            w.write(": warming\n\n");
            w.flush();
            response.flushBuffer();
        } catch (Exception ignored) {
            // 预热只是体感优化：失败就退回原来的行为，不影响后续事件
        }
    }

    private void sseEvent(jakarta.servlet.http.HttpServletResponse response, String event, String data)
            throws java.io.IOException {
        writeSseFrame(response, event, data, 0);
    }

    /**
     * SSE 早启：把响应头和第一个注释帧立刻推出去并 flush。
     *
     * <p>为什么值得单独写一个方法：日记伴侣在生成之前还要跑「情绪 + 意图 + RAG」三路并行
     * （实测 300~900ms），这期间如果连响应头都没发，浏览器就停在
     * 「请求已发出、等待响应」，用户体感是「发完消息，她没反应」。
     *
     * <p>注释帧以 {@code :} 开头，SSE 规范要求客户端忽略，前端解析器也只在有
     * {@code data:} 行时才派发事件，所以它不改变协议、不产生任何假事件；
     * 但它会强制把连接与缓冲区打通，并让前端的 stall 计时器复位。
     */
    /**
     * 带续读记录的事件帧。
     *
     * <p>顺序是<b>先记后写</b>：先在缓冲里分配 seq 落帧，再写网络。
     * 写失败（客户端已断）时缓冲里会留下一帧客户端其实没收到的东西——
     * 那正是续读要补的。反过来先写后记，断线那一刻的帧就永久丢了。
     */
    private void sseEvent(jakarta.servlet.http.HttpServletResponse response, SseReplayBuffer.Turn turn,
                          String event, String data) throws java.io.IOException {
        int seq = turn == null ? 0 : sseReplayBuffer.record(turn, event, data);
        writeSseFrame(response, event, data, seq);
    }

    /**
     * 写一个 SSE 事件帧：id: <seq>\nevent: <name>\n[data: ...]\n\n。多行 data 自动按 \n 拆分，兼容 \r\n。
     *
     * <p>id 行是 SSE 规范里的标准字段。前端是手写解析器（只读 event/data），
     * 加上它不影响现有客户端；换成原生 EventSource 时浏览器会自动记住它。
     */
    private void writeSseFrame(jakarta.servlet.http.HttpServletResponse response, String event, String data, int seq)
            throws java.io.IOException {
        java.io.PrintWriter w = response.getWriter();
        if (seq > 0) {
            w.write("id: ");
            w.write(Integer.toString(seq));
            w.write('\n');
        }
        w.write("event: ");
        w.write(event);
        w.write('\n');
        if (data != null) {
            String normalized = data.replace("\r\n", "\n").replace('\r', '\n');
            for (String line : normalized.split("\n", -1)) {
                w.write("data: ");
                w.write(line);
                w.write('\n');
            }
        }
        w.write('\n');
        w.flush();
    }
    /** 否定词：紧跟在情绪词前面时意思反转（「不是悲伤」= 不悲伤），计数时要跳过 */
    private static final java.util.regex.Pattern NEGATION_BEFORE = java.util.regex.Pattern.compile(
            "(?:不是|并不|才不|没有|不|没|无|别|非|莫)[^。！？，,.!?；;、\\s]{0,2}$");

    private String scanEmotion(String draft) {
        String[][] table = {
                {"不安", "担心", "焦虑", "害怕", "紧张", "不安", "忐忑", "恐慌", "迷茫", "彷徨", "不知所措"},
                {"惊讶", "惊讶", "意外", "震惊", "吃惊", "惊喜", "诧异", "没想到", "居然", "竟然"},
                {"怨恨", "怨恨", "愤怒", "生气", "恨", "嫌弃", "不公", "凭什么", "可恶", "恼火"},
                {"不开心", "不开心", "悲伤", "难过", "痛苦", "忧郁", "沮丧", "绝望", "孤独", "寂寞", "崩溃", "哭"},
                {"可爱", "可爱", "甜", "暖心", "感动", "幸福", "开心", "快乐", "感恩", "满足"},
                {"无语", "无语", "尴尬", "冷场", "呵呵", "算了", "服了", "离谱"}
        };
        String best = "默认";
        int bestCount = 0;
        for (String[] row : table) {
            int count = 0;
            for (int i = 1; i < row.length; i++) {
                String kw = row[i];
                int from = 0, idx;
                while ((idx = draft.indexOf(kw, from)) >= 0) {
                    from = idx + kw.length();
                    if (!isNegatedEmotion(draft, idx, kw)) count++;
                }
            }
            if (count > bestCount) { bestCount = count; best = row[0]; }
        }
        return best;
    }

    /**
     * 这个词是不是被前面的否定词否掉了：「我不是悲伤，我很开心」里的「悲伤」不算数（否则命中数相同、
     * 负面那行又排在前面，会把整体判成「不开心」）。
     * 另外「不开心」整体本身就是一个情绪词，不能被拆成「否定 + 开心」：遇到它要让「开心」那条跳过本词。
     */
    private boolean isNegatedEmotion(String draft, int idx, String kw) {
        boolean insideUnhappy = idx >= 1 && draft.startsWith("不开心", idx - 1);
        if (insideUnhappy) return !"不开心".equals(kw);
        int s = Math.max(0, idx - 3);
        return s < idx && NEGATION_BEFORE.matcher(draft.substring(s, idx)).find();
    }
    /** 情绪白名单校验：19 键并集 + 中文七词别名；输出仍是原来的中文标签，历史语义不变 */
    private String normalizeHerEmotion(String emotion) {
        String label = EmotionKeys.madelineLabel(emotion);
        return label == null ? "默认" : label;
    }

    @Override
    public Result summary(DiaryParam param) {
        SysUser user = UserThreadLocal.get();
        if (user == null) return Result.fail(403, "未登录");
        String content = param.getContent() == null ? "" : param.getContent();
        if (content.isEmpty()) return Result.fail(400, "内容为空");
        String snippet = content.substring(0, Math.min(600, content.length()));
        String prompt = PromptBuilder.diarySummary(personaService.getActive(user.getId()), snippet);
        String reply = aiClient.chatQuick(new java.util.ArrayList<>(java.util.Arrays.asList(
                new AiMessage("user", prompt))), false, aiClient.getModel(), user.getId());
        if (reply == null || reply.isEmpty()) {
            reply = "写完啦。今天这一页，我会替你记着的。";
        }
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("message", reply.trim());
        data.put("emotion", scanEmotion(snippet));
        return Result.success(data);
    }

    @Override
    public Result snapReflect(DiaryParam param) {
        SysUser user = UserThreadLocal.get();
        if (user == null) return Result.fail(403, "未登录");
        String content = param.getContent() == null ? "" : param.getContent();
        if (content.isEmpty()) return Result.fail(400, "内容为空");
        String prompt;
        if ("week".equals(param.getSnapType())) {
            // 周度快照：只喂情绪占比、原话片段、趋势，不喂日记全文，避免写成总结
            prompt = PromptBuilder.weeklySnapReflect(
                    param.getEmotion(), param.getKeySentences(), param.getTrend());
        } else {
            String snippet = content.substring(0, Math.min(1200, content.length()));
            String emotionCtx = (param.getEmotion() == null || param.getEmotion().isEmpty())
                    ? "" : "【这段时间已统计好的情绪数据】\n" + param.getEmotion() + "\n\n";
            prompt = "你是 Madeline，Celeste 的爬山女孩。你温暖、真诚、细腻。\n"
                    + emotionCtx
                    + "这是用户这段时间写下的日记合集：\n———\n" + snippet + "\n———\n\n"
                    + "请以 Madeline 的身份，回望这段日子，写一段简短温柔的感言（2-3 句）：先说说这些日记里最让你留意的东西，再给一句暖心的话。\n"
                    + "不要说教，不要罗列，像写在明信片背面的几行字。\n"
                    + "直接输出文字，不要 JSON，不要引号。";
        }
        String reply = aiClient.chatQuick(new java.util.ArrayList<>(java.util.Arrays.asList(
                new AiMessage("user", prompt))), false, aiClient.getModel(), null);
        if (reply == null || reply.isEmpty()) {
            reply = "这段日子回头看，每一页都写得认真。山记得你的每一步。";
        }
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("message", reply.trim());
        return Result.success(data);
    }

    private static final java.util.Set<String> EMOTION_WHITELIST = new java.util.HashSet<>(java.util.Arrays.asList(
            "开心", "平静", "期待", "满足", "不安", "悲伤", "孤独", "愤怒", "惊讶", "疲惫"));

    @Override
    public Result emotionAnalyze(DiaryParam param) {
        SysUser user = UserThreadLocal.get();
        if (user == null) return Result.fail(403, "未登录");
        String content = param.getContent() == null ? "" : param.getContent();
        if (content.isEmpty()) return Result.fail(400, "内容为空");
        String snippet = content.substring(0, Math.min(1500, content.length()));
        String reply = aiClient.chatQuick(new java.util.ArrayList<>(java.util.Arrays.asList(
                new AiMessage("user", PromptBuilder.emotionAnalyze(snippet)))), false, aiClient.getModel(), null);
        return Result.success(parseEmotionReply(reply, snippet));
    }

    /** 解析 AI 情绪分析结果；解析失败时降级为关键词统计 */
    private java.util.Map<String, Object> parseEmotionReply(String reply, String snippet) {
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        try {
            String json = reply == null ? "" : reply.trim();
            int start = json.indexOf('{');
            int end = json.lastIndexOf('}');
            if (start < 0 || end <= start) throw new IllegalArgumentException("no json");
            json = json.substring(start, end + 1);
            com.alibaba.fastjson.JSONObject obj = JSON.parseObject(json);
            com.alibaba.fastjson.JSONArray arr = obj.getJSONArray("emotions");
            java.util.List<java.util.Map<String, Object>> emotions = new java.util.ArrayList<>();
            String top = null;
            if (arr != null) {
                for (int i = 0; i < arr.size() && i < 4; i++) {
                    com.alibaba.fastjson.JSONObject e = arr.getJSONObject(i);
                    String name = e.getString("name");
                    Integer percent = e.getInteger("percent");
                    if (name == null || !EMOTION_WHITELIST.contains(name.trim())) continue;
                    java.util.Map<String, Object> item = new java.util.HashMap<>();
                    item.put("name", name.trim());
                    item.put("percent", percent == null ? 0 : Math.max(0, Math.min(100, percent)));
                    emotions.add(item);
                    if (top == null) top = name.trim();
                }
            }
            if (emotions.isEmpty()) throw new IllegalArgumentException("no valid emotion");
            data.put("emotions", emotions);
            data.put("topEmotion", top);
            Integer intensity = obj.getInteger("intensity");
            data.put("intensity", intensity == null ? 3 : Math.max(1, Math.min(5, intensity)));
            String valence = obj.getString("valence");
            data.put("valence", "positive".equals(valence) || "negative".equals(valence) ? valence : "neutral");
            String energy = obj.getString("energy");
            data.put("energy", "high".equals(energy) || "low".equals(energy) ? energy : "medium");
            java.util.List<String> events = new java.util.ArrayList<>();
            com.alibaba.fastjson.JSONArray evArr = obj.getJSONArray("events");
            if (evArr != null) {
                for (int i = 0; i < evArr.size() && i < 3; i++) {
                    String ev = evArr.getString(i);
                    if (ev != null && !ev.trim().isEmpty() && ev.trim().length() <= 50) events.add(ev.trim());
                }
            }
            data.put("events", events);
            String concern = obj.getString("concern");
            data.put("concern", concern == null ? "" : concern.trim());
            String key = obj.getString("keySentence");
            data.put("keySentence", key == null ? "" : key.trim());
        } catch (Exception e) {
            String fallback = scanEmotion(snippet);
            java.util.Map<String, Object> item = new java.util.HashMap<>();
            item.put("name", fallback);
            item.put("percent", 100);
            data.put("emotions", java.util.Collections.singletonList(item));
            data.put("topEmotion", fallback);
            data.put("intensity", 3);
            data.put("valence", "neutral");
            data.put("energy", "medium");
            data.put("events", new java.util.ArrayList<String>());
            data.put("concern", "");
            data.put("keySentence", "");
        }
        return data;
    }

    @Override
    public Result oshiroChat(String message, List<String> history) {
        try {
            List<String> historyLines = history == null ? new ArrayList<>() : history;
            String prompt = PromptBuilder.oshiroChat(historyLines);
            String reply = aiClient.chatQuick(new ArrayList<>(java.util.Arrays.asList(
                    new AiMessage("user", prompt))), false, aiClient.getModel(), null);
            if (reply == null || reply.isBlank()) {
                reply = "（Oshiro 正在擦茶壶，耳朵有点红，没听清。你可以再说一遍吗？）";
            }
            java.util.Map<String, Object> data = new java.util.HashMap<>();
            data.put("message", reply.trim());
            data.put("emotion", "默认");
            return Result.success(data);
        } catch (Exception e) {
            java.util.Map<String, Object> fallback = new java.util.HashMap<>();
            fallback.put("message", "（Oshiro 正在擦茶壶，耳朵有点红，没听清。你可以再说一遍吗？）");
            fallback.put("emotion", "不安");
            return Result.success(fallback);
        }
    }

    /** Badeline 每次请求即时构建的上下文；禁止缓存——提示词跟着当下日记状态走 */
    private static final class BadelinePrompt {
        final String userId;
        final String message;
        final List<AiMessage> messages;
        final String stage;
        final String sessionAnchor;
        final int turnId;
        BadelinePrompt(String userId, String message, List<AiMessage> messages,
                       String stage, String sessionAnchor, int turnId) {
            this.userId = userId;
            this.message = message;
            this.messages = messages;
            this.stage = stage;
            this.sessionAnchor = sessionAnchor;
            this.turnId = turnId;
        }
    }

    /**
     * Badeline 聊天准备：登录校验之后的所有「每次请求重算」逻辑。
     * 近十篇日记、关系状态、历史解析、提示词、RAG、消息组装全部现算，不做任何缓存/模板复用。
     */
    private BadelinePrompt prepareBadelinePrompt(SysUser user, String message,
                                                 List<ChatTurn> historyTurns, List<HeartItem> hearts) {
        String userId = user.getId();
        String userName = user.getNickname() != null && !user.getNickname().isBlank()
                ? user.getNickname() : user.getAccount();

        // ===== 方案C：关系状态（由日记自然推导，不硬推阶段） =====
        List<Diary> recent = diaryMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Diary>()
                        .eq(Diary::getUserId, userId)
                        .eq(Diary::getType, "day")
                        .orderByDesc(Diary::getCreateDate)
                        .last("limit 10"));
        Diary first = diaryMapper.selectOne(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Diary>()
                        .eq(Diary::getUserId, userId)
                        .eq(Diary::getType, "day")
                        .orderByAsc(Diary::getCreateDate)
                        .last("limit 1"));
        int dayCount = 1;
        if (first != null && first.getCreateDate() != null) {
            dayCount = 1 + (int) ((System.currentTimeMillis() - first.getCreateDate().getTime()) / 86400000L);
        }
        long now = System.currentTimeMillis();
        int gapDays = (recent.isEmpty() || recent.get(0).getCreateDate() == null) ? -1
                : (int) ((now - recent.get(0).getCreateDate().getTime()) / 86400000L);
        int prevGap = -1;
        if (recent.size() >= 2 && recent.get(0).getCreateDate() != null && recent.get(1).getCreateDate() != null) {
            prevGap = (int) ((recent.get(0).getCreateDate().getTime() - recent.get(1).getCreateDate().getTime()) / 86400000L);
        }

        // ===== 对话历史（先解析，供「上次互动」用） =====
        List<AiMessage> history = new ArrayList<>();
        String lastAssistant = null;
        String sessionAnchor = null;
        if (historyTurns != null) {
            for (ChatTurn turn : historyTurns) {
                if (turn == null) continue;
                String c = turn.getContent();
                if (c == null || c.trim().isEmpty()) continue;
                String r = "assistant".equals(turn.getRole()) ? "assistant" : "user";
                history.add(new AiMessage(r, c));
                if ("assistant".equals(r)) lastAssistant = c;
                if ("user".equals(r) && sessionAnchor == null) sessionAnchor = c.trim();
            }
        }
        if (history.size() > 10) {
            history = new ArrayList<>(history.subList(history.size() - 10, history.size()));
        }
        if (sessionAnchor == null || sessionAnchor.isBlank()) sessionAnchor = message.trim();
        if (lastAssistant != null) {
            lastAssistant = lastAssistant.trim();
            if (lastAssistant.length() > 60) lastAssistant = lastAssistant.substring(0, 60) + "…";
        }

        String[] state = badelineState(recent, dayCount, gapDays, prevGap);
        String background = PromptBuilder.badelineBackground(userName, dayCount, state[0], gapDays,
                state[1], state[2], state[3], badelineHeartsLine(hearts), lastAssistant);

        // ===== 组装消息：system(人设+背景) + RAG + 最近历史 + 本条 =====
        List<AiMessage> messages = new ArrayList<>();
        messages.add(new AiMessage("system", PromptBuilder.badelineSystem(background)));
        try {
            List<com.mszlu.blog.vo.ContextChunk> context = memoryService.searchContext(userId, message.trim(), 4);
            if (context != null && !context.isEmpty()) {
                messages.add(new AiMessage("system", PromptBuilder.contextBlock(context)));
            }
        } catch (Exception ignored) {
        }
        messages.addAll(history);
        messages.add(new AiMessage("user", message.trim()));

        return new BadelinePrompt(userId, message.trim(), messages, state[2],
                sessionAnchor, Math.max(1, history.size() / 2 + 1));
    }

    @Override
    public Result badelineChat(String message, List<ChatTurn> history, List<HeartItem> hearts) {
        SysUser user = UserThreadLocal.get();
        if (user == null) {
            return Result.fail(403, "未登录");
        }
        if (message == null || message.trim().isEmpty()) {
            return Result.fail(400, "消息不能为空");
        }
        BadelinePrompt ctx = prepareBadelinePrompt(user, message, history, hearts);

        String reply = aiClient.chat(ctx.messages);
        String rawReply = reply;
        if (reply == null || reply.isBlank()) {
            reply = "……信号不好。别以为这样就能跳过这段对话。";
        }
        reply = reply.trim();
        // 情绪标记：提示词要求首行 [emotion:xxx]，剥离后下发给前端驱动立绘；缺失则前端按台词自行推断
        String emotion = "";
        java.util.regex.Matcher em = BADELINE_EMOTION_PREFIX.matcher(reply);
        if (em.find()) {
            emotion = em.group(1).toLowerCase();
            reply = reply.substring(em.end()).trim();
        }
        boolean blankReplyFallback = false;
        if (reply.isBlank()) {
            reply = "……";
            blankReplyFallback = true;
        }
        try {
            String filterReason = (rawReply == null || rawReply.isBlank()) ? "empty_fallback"
                    : (blankReplyFallback ? "blank_fallback"
                    : (!emotion.isEmpty() ? "emotion_marker_stripped" : "ok"));
            writeRawModelLog(ctx.userId,
                    badelineSessionId(ctx),
                    ctx.turnId,
                    "badeline",
                    "source=chat;stage=" + ctx.stage + ";promptHash="
                            + Integer.toHexString(ctx.messages.get(0).getContent().hashCode()),
                    ctx.message,
                    joinSystemMessages(ctx.messages),
                    rawReply,
                    reply,
                    filterReason);
        } catch (Exception e) {
            log.warn("badelineChat 日志写入失败: {}", e.getMessage());
        }
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("message", reply);
        data.put("emotion", emotion);
        data.put("stage", ctx.stage);
        return Result.success(data);
    }

    /** Badeline 聊天日志的稳定会话键（同一用户 + 同一会话起点） */
    private String badelineSessionId(BadelinePrompt ctx) {
        return "badeline:" + Integer.toHexString(ctx.userId.hashCode()) + ":"
                + Integer.toHexString(ctx.sessionAnchor.hashCode());
    }

    /**
     * Badeline 影子聊天流式版：SSE 边生成边推。
     * 事件帧：emotion（情绪，可能缺席）/ delta（文本增量）/ done（结束元信息）/ error（失败）。
     * 准备逻辑与阻塞版共用 prepareBadelinePrompt，每次请求现算。
     */
    @Override
    public void badelineChatStream(String message, List<ChatTurn> history, List<HeartItem> hearts,
                                   jakarta.servlet.http.HttpServletResponse response) {
        // 首字延迟的计时零点：从进方法就开始算，用户等待的每一毫秒都在这条线上
        long requestStart = System.currentTimeMillis();
        response.setContentType("text/event-stream;charset=UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");

        SysUser user = UserThreadLocal.get();
        if (user == null) {
            sseError(response, "未登录");
            return;
        }
        if (message == null || message.trim().isEmpty()) {
            sseError(response, "消息不能为空");
            return;
        }

        // 先 flush 一个注释帧：前端立刻拿到响应头，"正在输入"马上可见，
        // 不必等下面的 prepare（含一次 embedding 往返）跑完
        sseWarmup(response);
        boolean traceOwner = aiTraceRecorder.begin("badeline_chat", user.getId(),
                message.length() > 60 ? message.substring(0, 60) : message);

        BadelinePrompt ctx;
        long prepareStart = System.currentTimeMillis();
        try {
            ctx = prepareBadelinePrompt(user, message, history, hearts);
        } catch (Exception e) {
            log.warn("badeline 流式准备失败 userId={}", user.getId(), e);
            if (traceOwner) {
                aiTraceRecorder.end(false, e);
            }
            sseError(response, "准备对话失败");
            return;
        }
        // 这段串行跑两次 DB 查询 + 一次 embedding 网络往返，是首字延迟里"本地那部分"的全部
        aiTraceRecorder.mark("prepare", "对话准备(DB+embed)", prepareStart, null);

        StringBuilder full = new StringBuilder();      // 模型原始输出（日志用）
        StringBuilder rawBuf = new StringBuilder();    // 尚未处理的流片段
        StringBuilder emitted = new StringBuilder();   // 已放行文本
        boolean[] headDone = {false};                  // 头部 [emotion:xxx] 是否已解析完
        boolean[] emotionSent = {false};
        boolean[] aborted = {false};                   // 客户端断开
        boolean[] failed = {false};                    // 上游/生成失败
        String[] streamRet = {null};                   // streamChat 返回值：null = 上游中途失败
        String[] emotionOut = {""};
        boolean[] firstFrameDone = {false};            // 首帧是否已记账（只记一次）

        try {
            streamRet[0] = aiClient.streamChat(ctx.messages, delta -> {
                if (delta == null || delta.isEmpty()) return;
                // 首个增量到达 == 首字延迟的终点；从这之后都是"边出边看"，
                // 所以这条埋点单独记，才能和上游排队时间区分开
                if (!firstFrameDone[0]) {
                    firstFrameDone[0] = true;
                    long ttft = System.currentTimeMillis() - requestStart;
                    aiTraceRecorder.mark("ttft", "上游首帧", requestStart, null);
                    log.info("badeline 首字延迟 userId={} ttft={}ms", ctx.userId, ttft);
                }
                full.append(delta);
                rawBuf.append(delta);
                try {
                    // 1) 头部压住：标记闭合前不发任何字节，绝不让 [emotion:xxx] 漏进正文
                    if (!headDone[0]) {
                        String s = rawBuf.toString();
                        int i = 0;
                        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
                        if (i >= s.length()) { rawBuf.setLength(0); return; }
                        if (i > 0) { rawBuf.delete(0, i); s = rawBuf.toString(); }
                        if (s.charAt(0) == '[') {
                            int close = s.indexOf(']');
                            if (close < 0) {
                                // 闭合符还没吐出来：继续压住；超过 32 字仍无闭合则按普通正文处理
                                if (s.length() < 32) return;
                            } else {
                                java.util.regex.Matcher em = BADELINE_EMOTION_PREFIX.matcher(s);
                                if (em.lookingAt()) {
                                    emotionOut[0] = em.group(1).toLowerCase();
                                    rawBuf.setLength(0);
                                    rawBuf.append(s.substring(em.end()));
                                }
                            }
                        }
                        headDone[0] = true;
                    }

                    if (!emotionSent[0]) {
                        if (!emotionOut[0].isEmpty()) sseEvent(response, "emotion", emotionOut[0]);
                        emotionSent[0] = true;
                    }
                    if (rawBuf.length() > 0) {
                        String out = rawBuf.toString();
                        rawBuf.setLength(0);
                        if (emitted.length() == 0) out = out.stripLeading();   // 对齐阻塞版 reply.trim()
                        if (!out.isEmpty()) {
                            sseEvent(response, "delta", out);
                            emitted.append(out);
                        }
                    }
                } catch (java.io.IOException io) {
                    aborted[0] = true;
                    throw new RuntimeException("client disconnected", io);
                }
            });
        } catch (Exception e) {
            if (aborted[0]) {
                log.info("badeline 流式输出中断（客户端断开） userId={}", ctx.userId);
            } else {
                failed[0] = true;
                log.warn("badeline 流式反馈中断 userId={}", ctx.userId, e);
            }
        }

        // 客户端中途断开：不再写响应；原始模型输出照常落日志，收尾完整
        if (aborted[0]) {
            safeWriteBadelineLog(ctx, full.toString(), emitted.toString(), "client_aborted");
            if (traceOwner) {
                aiTraceRecorder.end(false, null);
            }
            return;
        }
        // streamChat 返回 null 表示上游中途失败/未拿到内容：即使已有部分文本，也要以 error 收口
        if (streamRet[0] == null) failed[0] = true;

        // 流在情绪标记中途结束：宁可丢弃残片，也不把 "[emotion:sa" 当正文发出去
        if (!headDone[0] && rawBuf.length() > 0
                && rawBuf.charAt(0) == '[' && rawBuf.indexOf("]") < 0) {
            rawBuf.setLength(0);
        } else if (rawBuf.length() > 0) {
            String tail = rawBuf.toString();
            rawBuf.setLength(0);
            try {
                if (!emotionSent[0]) {
                    if (!emotionOut[0].isEmpty()) sseEvent(response, "emotion", emotionOut[0]);
                    emotionSent[0] = true;
                }
                if (emitted.length() == 0) tail = tail.stripLeading();
                if (!tail.isEmpty()) {
                    sseEvent(response, "delta", tail);
                    emitted.append(tail);
                }
            } catch (java.io.IOException io) {
                log.info("badeline SSE 收尾写入中断 userId={}", ctx.userId);
                safeWriteBadelineLog(ctx, full.toString(), emitted.toString(), "client_aborted");
                if (traceOwner) {
                    aiTraceRecorder.end(false, null);
                }
                return;
            }
        }

        String filterReason;
        if (failed[0]) filterReason = "stream_error";
        else if (full.length() == 0) filterReason = "empty_fallback";
        else if (emitted.length() == 0) filterReason = "blank_fallback";
        else if (!emotionOut[0].isEmpty()) filterReason = "emotion_marker_stripped";
        else filterReason = "ok";
        safeWriteBadelineLog(ctx, full.toString(), emitted.toString(), filterReason);

        if (failed[0] || full.length() == 0) {
            if (traceOwner) {
                aiTraceRecorder.end(false, null);
            }
            sseError(response, "生成失败");
            return;
        }

        java.util.Map<String, Object> done = new java.util.HashMap<>();
        done.put("emotion", emotionOut[0]);
        String label = EmotionKeys.badelineLabel(emotionOut[0]);
        done.put("label", label == null ? "" : label);
        done.put("stage", ctx.stage);
        done.put("len", emitted.length());
        try {
            sseEvent(response, "done", JSON.toJSONString(done));
        } catch (java.io.IOException io) {
            log.info("badeline SSE done 写入中断 userId={}", ctx.userId);
        }
        if (traceOwner) {
            aiTraceRecorder.end(true, null);
        }
    }

    /** 流式链路里写日志：任何异常都吞掉，不影响收尾 */
    private void safeWriteBadelineLog(BadelinePrompt ctx, String raw, String filtered, String reason) {
        try {
            writeRawModelLog(ctx.userId, badelineSessionId(ctx), ctx.turnId, "badeline",
                    "source=chat;stage=" + ctx.stage + ";promptHash="
                            + Integer.toHexString(ctx.messages.get(0).getContent().hashCode()),
                    ctx.message, joinSystemMessages(ctx.messages), raw, filtered, reason);
        } catch (Exception e) {
            log.warn("badelineChatStream 日志写入失败: {}", e.getMessage());
        }
    }

    /** 流式链路里发 error 帧：HTTP 保持 200，让前端仍能读到事件体 */
    private void sseError(jakarta.servlet.http.HttpServletResponse response, String msg) {
        try {
            sseEvent(response, "error", msg);
        } catch (java.io.IOException ignored) {
        }
    }

    /**
     * 保存梦境日记（type=dream，与普通日记完全分开），并让 Madeline 用"读完梦的感受"口吻回应。
     * 梦境不跑白天那套情绪统计（analyzeEmotionAsync 仅服务普通日记），但照常提取记忆/分片入 RAG。
     */
    @Override
    public Result saveDream(DiaryParam param) {
        SysUser user = UserThreadLocal.get();
        if (user == null) return Result.fail(403, "未登录");
        String content = param.getContent() == null ? "" : param.getContent().trim();
        if (content.isEmpty()) return Result.fail(400, "梦的内容为空");
        String userName = user.getNickname() != null && !user.getNickname().isBlank()
                ? user.getNickname() : user.getAccount();

        param.setType("dream");
        Result saved = save(param);   // 复用统一落库（含记忆提取/分片入 RAG）
        String dreamId = saved.getData() == null ? null : String.valueOf(saved.getData());
        if (!saved.isSuccess()) return saved;

        String snippet = content.length() > 1500 ? content.substring(0, 1500) : content;
        Persona persona = personaService.getActive(user.getId());
        List<Memory> memories = memoryService.getRelevant(user.getId(), snippet);
        String prompt = PromptBuilder.dreamReading(persona, memories, userName, snippet);
        String rawReply = aiClient.chat(new ArrayList<>(java.util.Arrays.asList(
                new AiMessage("user", prompt))));
        String reply = rawReply;
        boolean emptyFallback = false;
        if (reply == null || reply.isBlank()) {
            reply = "……我记得这个梦的感觉。等天亮了，我们再慢慢说。";
            emptyFallback = true;
        }
        String finalReply = reply.trim();
        try {
            writeRawModelLog(user.getId(), "dream:" + (dreamId == null ? "unknown" : dreamId), 1,
                    "dream_read",
                    "source=read_dream;role=user_prompt;promptHash=" + Integer.toHexString(prompt.hashCode()),
                    snippet, prompt, rawReply, finalReply,
                    emptyFallback ? "empty_fallback" : "ok");
        } catch (Exception e) {
            log.warn("saveDream 日志写入失败: {}", e.getMessage());
        }

        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("id", dreamId);
        data.put("message", finalReply);
        return Result.success(data);
    }

    /**
     * Badeline 夜话：读指定的一篇梦境日记，按梦的上下文多轮对话。
     * message 为空且无历史 → 她先开口评论这个梦；情绪标记复用 [emotion:xxx] 约定驱动立绘。
     */
    @Override
    public Result dreamNightTalk(String dreamId, String message, List<ChatTurn> history) {
        SysUser user = UserThreadLocal.get();
        if (user == null) return Result.fail(403, "未登录");
        String userId = user.getId();
        DreamNightCtx ctx = buildDreamNightCtx(user, dreamId, message, history);
        if (ctx.errCode != 0) return Result.fail(ctx.errCode, ctx.errMsg);
        Diary dream = ctx.dream;
        List<AiMessage> messages = ctx.messages;
        String say = ctx.say;

        String reply = aiClient.chat(messages);
        String rawReply = reply;
        boolean emptyFallback = false;
        if (reply == null || reply.isBlank()) {
            reply = "……梦里那么能跑，醒了倒没话了？";
            emptyFallback = true;
        }
        reply = reply.trim();
        String emotion = "";
        java.util.regex.Matcher em = java.util.regex.Pattern
                .compile("^\\[emotion\\s*:\\s*([a-zA-Z]{1,12})\\]\\s*").matcher(reply);
        if (em.find()) {
            emotion = em.group(1).toLowerCase();
            reply = reply.substring(em.end()).trim();
        }
        boolean blankReplyFallback = false;
        if (reply.isBlank()) {
            reply = "……";
            blankReplyFallback = true;
        }
        try {
            String filterReason = emptyFallback ? "empty_fallback"
                    : (blankReplyFallback ? "blank_fallback"
                    : (!emotion.isEmpty() ? "emotion_marker_stripped" : "ok"));
            writeRawModelLog(userId, "night:" + dream.getId(), Math.max(1, ctx.historyCount / 2 + 1),
                    "dream_night",
                    "source=night_talk;promptHash="
                            + Integer.toHexString(messages.get(0).getContent().hashCode()),
                    say.isEmpty() ? "（开场）" : say,
                    joinSystemMessages(messages),
                    rawReply, reply, filterReason);
        } catch (Exception e) {
            log.warn("dreamNightTalk 日志写入失败: {}", e.getMessage());
        }

        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("message", reply);
        data.put("emotion", emotion);
        data.put("dreamId", dream.getId());
        return Result.success(data);
    }

    /** 梦境夜话的提示词上下文：阻塞版与流式版共用，避免两套构建逻辑漂移 */
    private static final class DreamNightCtx {
        private Diary dream;
        private List<AiMessage> messages;
        private String say;
        private int historyCount;
        private int errCode;
        private String errMsg;
    }

    /**
     * 构建梦境夜话的 messages。errCode != 0 表示前置条件不满足，errMsg 与阻塞版返回文案一致，可直接下发。
     */
    private DreamNightCtx buildDreamNightCtx(SysUser user, String dreamId, String message,
                                             List<ChatTurn> history) {
        DreamNightCtx ctx = new DreamNightCtx();
        String userId = user.getId();
        String userName = user.getNickname() != null && !user.getNickname().isBlank()
                ? user.getNickname() : user.getAccount();

        Diary dream = null;
        if (dreamId != null && !dreamId.isBlank()) {
            dream = diaryMapper.selectById(dreamId);
            // 只能读自己的梦
            if (dream != null && !userId.equals(dream.getUserId())) dream = null;
        }
        if (dream == null) {
            dream = diaryMapper.selectOne(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Diary>()
                            .eq(Diary::getUserId, userId)
                            .eq(Diary::getType, "dream")
                            .orderByDesc(Diary::getCreateDate)
                            .last("limit 1"));
        }
        if (dream == null || dream.getContent() == null || dream.getContent().isBlank()) {
            ctx.errCode = 404;
            ctx.errMsg = "还没有写下的梦。先把梦记下来，她才读得到。";
            return ctx;
        }
        String dreamText = dream.getContent();
        if (dreamText.length() > 1800) dreamText = dreamText.substring(0, 1800);

        List<AiMessage> historyMessages = new ArrayList<>();
        if (history != null) {
            for (ChatTurn turn : history) {
                if (turn == null) continue;
                String c = turn.getContent();
                if (c == null || c.trim().isEmpty()) continue;
                historyMessages.add(new AiMessage("assistant".equals(turn.getRole()) ? "assistant" : "user", c));
            }
        }
        if (historyMessages.size() > 10) {
            historyMessages = new ArrayList<>(historyMessages.subList(historyMessages.size() - 10, historyMessages.size()));
        }

        List<AiMessage> messages = new ArrayList<>();
        messages.add(new AiMessage("system",
                PromptBuilder.badelineSystem(PromptBuilder.badelineDreamBackground(userName, dreamText))));
        messages.addAll(historyMessages);
        String say = message == null ? "" : message.trim();
        if (say.isEmpty()) {
            if (!historyMessages.isEmpty()) {
                ctx.errCode = 400;
                ctx.errMsg = "消息不能为空";
                return ctx;
            }
            // 开场：由 Badeline 先评论这个梦（提示词背景块里已交代开场规则）
            messages.add(new AiMessage("user", "（她刚把梦写完，抬头看见了你。）"));
        } else {
            messages.add(new AiMessage("user", say));
        }

        ctx.dream = dream;
        ctx.messages = messages;
        ctx.say = say;
        ctx.historyCount = historyMessages.size();
        return ctx;
    }

    /**
     * 带 [emotion:xxx] 头部缓冲的 SSE 文本转发器。
     * <p>
     * 模型第一行是情绪标记，标记闭合前不能向外发任何字节——否则 "[emotion:sa" 这种残片
     * 会当作正文闪出来。流正常结束时标记仍未闭合，则整段丢弃。
     */
    private final class EmotionHeadSse {

        private final jakarta.servlet.http.HttpServletResponse response;
        private final StringBuilder full = new StringBuilder();      // 模型原始输出（落日志用）
        private final StringBuilder raw = new StringBuilder();       // 尚未处理的流片段
        private final StringBuilder emitted = new StringBuilder();   // 已放行的正文
        private boolean headDone;
        private boolean emotionSent;
        private String emotion = "";

        private EmotionHeadSse(jakarta.servlet.http.HttpServletResponse response) {
            this.response = response;
        }

        private void accept(String delta) throws java.io.IOException {
            if (delta == null || delta.isEmpty()) return;
            full.append(delta);
            raw.append(delta);
            if (!headDone) {
                String s = raw.toString();
                int i = 0;
                while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
                if (i >= s.length()) { raw.setLength(0); return; }
                if (i > 0) { raw.delete(0, i); s = raw.toString(); }
                if (s.charAt(0) == '[') {
                    int close = s.indexOf(']');
                    if (close < 0) {
                        // 闭合符还没吐出来：继续压住；超过 32 字仍无闭合则按普通正文处理
                        if (s.length() < 32) return;
                    } else {
                        java.util.regex.Matcher em = BADELINE_EMOTION_PREFIX.matcher(s);
                        if (em.lookingAt()) {
                            emotion = em.group(1).toLowerCase();
                            raw.setLength(0);
                            raw.append(s.substring(em.end()));
                        }
                    }
                }
                headDone = true;
            }
            if (!emotionSent) {
                if (!emotion.isEmpty()) sseEvent(response, "emotion", emotion);
                emotionSent = true;
            }
            if (raw.length() > 0) {
                String out = raw.toString();
                raw.setLength(0);
                if (emitted.length() == 0) out = out.stripLeading();
                if (!out.isEmpty()) {
                    sseEvent(response, "delta", out);
                    emitted.append(out);
                }
            }
        }

        /** 收尾：把缓冲区剩余正文吐出去；中途截断的情绪标记直接丢弃 */
        private void finish() throws java.io.IOException {
            if (!headDone && raw.length() > 0 && raw.charAt(0) == '[' && raw.indexOf("]") < 0) {
                raw.setLength(0);
                return;
            }
            if (raw.length() == 0) return;
            String tail = raw.toString();
            raw.setLength(0);
            if (!emotionSent) {
                if (!emotion.isEmpty()) sseEvent(response, "emotion", emotion);
                emotionSent = true;
            }
            if (emitted.length() == 0) tail = tail.stripLeading();
            if (!tail.isEmpty()) {
                sseEvent(response, "delta", tail);
                emitted.append(tail);
            }
        }
    }

    /**
     * 梦境夜话流式版：边生成边推，首字延迟从「整段生成完」降到「第一个 token」。
     * 与阻塞版共用 {@link #buildDreamNightCtx}，提示词与降级文案完全一致。
     */
    @Override
    public void dreamNightTalkStream(String dreamId, String message, List<ChatTurn> history,
                                     jakarta.servlet.http.HttpServletResponse response) {
        sseWarmup(response);

        SysUser user = UserThreadLocal.get();
        if (user == null) { sseError(response, "未登录"); return; }

        DreamNightCtx ctx;
        try {
            ctx = buildDreamNightCtx(user, dreamId, message, history);
        } catch (Exception e) {
            log.warn("梦境夜话流式准备失败 userId={}", user.getId(), e);
            sseError(response, "准备对话失败");
            return;
        }
        if (ctx.errCode != 0) { sseError(response, ctx.errMsg); return; }

        String userId = user.getId();
        EmotionHeadSse sse = new EmotionHeadSse(response);
        boolean[] aborted = {false};
        boolean[] failed = {false};
        String[] streamRet = {null};

        try {
            streamRet[0] = aiClient.streamChat(ctx.messages, delta -> {
                try {
                    sse.accept(delta);
                } catch (java.io.IOException io) {
                    aborted[0] = true;
                    throw new RuntimeException("client disconnected", io);
                }
            });
        } catch (Exception e) {
            if (aborted[0]) {
                log.info("梦境夜话流式输出中断（客户端断开） userId={}", userId);
            } else {
                failed[0] = true;
                log.warn("梦境夜话流式反馈中断 userId={}", userId, e);
            }
        }

        if (aborted[0]) return;
        // streamChat 返回 null 表示上游中途失败：即使已有部分文本，也以 error 收口
        if (streamRet[0] == null) failed[0] = true;

        try {
            sse.finish();
        } catch (java.io.IOException io) {
            log.info("梦境夜话 SSE 收尾写入中断 userId={}", userId);
            return;
        }

        String filterReason;
        if (failed[0]) filterReason = "stream_error";
        else if (sse.full.length() == 0) filterReason = "empty_fallback";
        else if (sse.emitted.length() == 0) filterReason = "blank_fallback";
        else if (!sse.emotion.isEmpty()) filterReason = "emotion_marker_stripped";
        else filterReason = "ok";
        try {
            writeRawModelLog(userId, "night:" + ctx.dream.getId(), Math.max(1, ctx.historyCount / 2 + 1),
                    "dream_night",
                    "source=night_talk_stream;promptHash="
                            + Integer.toHexString(ctx.messages.get(0).getContent().hashCode()),
                    ctx.say.isEmpty() ? "（开场）" : ctx.say,
                    joinSystemMessages(ctx.messages),
                    sse.full.toString(), sse.emitted.toString(), filterReason);
        } catch (Exception e) {
            log.warn("dreamNightTalkStream 日志写入失败: {}", e.getMessage());
        }

        if (failed[0] || sse.full.length() == 0) {
            sseError(response, "生成失败");
            return;
        }

        java.util.Map<String, Object> done = new java.util.HashMap<>();
        done.put("emotion", sse.emotion);
        done.put("dreamId", ctx.dream.getId());
        try {
            sseEvent(response, "done", JSON.toJSONString(done));
        } catch (java.io.IOException io) {
            log.info("梦境夜话 SSE done 写入中断 userId={}", userId);
        }
    }

    /**
     * 写入 AI 原始输出日志。任何异常都必须吞掉，绝不能影响回复主流程。
     */
    private void writeRawModelLog(String userId, String sessionId, int turnId, String triggerType,
                                  String triggerDetail, String userDraft, String systemPrompt,
                                  String modelRaw, String filteredResponse, String filterReason) {
        try {
            DiaryChatLog logEntity = new DiaryChatLog();
            logEntity.setUserId(userId);
            logEntity.setSessionId(sessionId);
            logEntity.setTurnId(turnId);
            logEntity.setTriggerType(triggerType);
            logEntity.setTriggerDetail(triggerDetail);
            logEntity.setUserDraft(userDraft);
            logEntity.setSystemPrompt(systemPrompt);
            logEntity.setModelRaw(modelRaw);
            logEntity.setFilteredResponse(filteredResponse);
            logEntity.setFilterReason(filterReason);
            chatLogService.write(logEntity);
        } catch (Exception e) {
            log.warn("模型原始输出日志写入失败 sessionId={}: {}", sessionId, e.getMessage());
        }
    }

    /**
     * 拼接下发给模型的全部 system 消息，仅用于日志，不参与模型调用。
     */
    private String joinSystemMessages(List<AiMessage> messages) {
        StringBuilder sb = new StringBuilder();
        if (messages == null) return "";
        for (AiMessage m : messages) {
            if (m != null && "system".equals(m.getRole()) && m.getContent() != null) {
                if (sb.length() > 0) sb.append("\n\n");
                sb.append(m.getContent());
            }
        }
        return sb.toString();
    }

    /**
     * 由近期日记软推导 Badeline 的关系状态：[情绪轨迹, 近期模式, 阶段, 阶段说明]
     * 对应文档六阶段（追逐/对峙/谷底/并肩/山顶/告别），但让它从内容自然浮现，不硬排日程。
     * 情绪词集合与阈值集中在 BadelineStageRules，调参不改本类。
     */
    private String[] badelineState(List<Diary> recentDesc, int dayCount, int gapDays, int prevGap) {
        String[] out = {"", "", "", ""};
        List<String> emos = new ArrayList<>();
        for (Diary d : recentDesc) {
            if (d.getEmotion() != null && !d.getEmotion().isEmpty()) emos.add(d.getEmotion());
        }
        java.util.Collections.reverse(emos); // 旧→新
        out[0] = emos.isEmpty() ? "（未标注）" : String.join("、", emos);

        String[] rule = badelineStageRules.evaluate(emos, dayCount, gapDays, prevGap);
        out[1] = rule[0];
        out[2] = rule[1];
        out[3] = rule[2];
        return out;
    }

    /** 四心光谱：前端心之水晶数组 → 「红x 蓝x 黄x；名字…」，无数据返回 null */
    private String badelineHeartsLine(List<HeartItem> hearts) {
        if (hearts == null || hearts.isEmpty()) return null;
        int red = 0, blue = 0, yellow = 0;
        List<String> allNames = new ArrayList<>();
        for (HeartItem o : hearts) {
            if (o == null) continue;
            String c = o.getColor();
            if ("red".equals(c)) red++;
            else if ("yellow".equals(c)) yellow++;
            else blue++;
            String t = o.getTitle();
            if (t != null && !t.isBlank()) allNames.add("「" + t.trim() + "」");
        }
        // 心可无限炼制：比例全量统计，名字只取最近 4 颗，避免背景块无限增长
        List<String> names = allNames.size() > 4
                ? allNames.subList(allNames.size() - 4, allNames.size()) : allNames;
        StringBuilder sb = new StringBuilder();
        sb.append("红").append(red).append(" 蓝").append(blue).append(" 黄").append(yellow);
        if (!names.isEmpty()) {
            sb.append("；它们的名字").append(String.join("、", names)).append("——这些名字是你的自我意象的一部分");
        }
        return sb.toString();
    }

    @Override
    public Result featherKeyword() {
        SysUser user = UserThreadLocal.get();
        if (user == null) return Result.fail(403, "未登录");
        String userId = user.getId();

        com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Diary> wrapper =
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>();
        wrapper.eq(Diary::getUserId, userId);
        wrapper.orderByDesc(Diary::getUpdateDate);
        wrapper.last("limit 1");
        List<Diary> list = diaryMapper.selectList(wrapper);

        if (list.isEmpty()) {
            java.util.Map<String, Object> data = new java.util.HashMap<>();
            data.put("keyword", null);
            return Result.success(data);
        }
        String content = list.get(0).getContent();
        if (content != null && content.length() > 1500) content = content.substring(0, 1500);
        String prompt = "从下面这段日记里提取一个最核心的关键词（2-4个汉字），只返回关键词本身，不要其他内容：\n\n" + content;
        String reply = aiClient.chatQuick(new java.util.ArrayList<>(java.util.Arrays.asList(
                new AiMessage("user", prompt))), false, aiClient.getModel(), null);
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("keyword", reply != null ? reply.trim().replaceAll("[\\s\\n]+", "") : null);
        return Result.success(data);
    }

    /** 情绪统计：各情绪出现次数 + 按月趋势（仅普通日记，排除梦境） */
    @Override
    public Result emotionStats() {
        SysUser user = UserThreadLocal.get();
        if (user == null) return Result.fail(403, "未登录");
        String userId = user.getId();

        com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<Diary> wrapper =
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>();
        wrapper.eq(Diary::getUserId, userId);
        wrapper.eq(Diary::getType, "day");
        wrapper.isNotNull(Diary::getEmotion);
        wrapper.select(Diary::getEmotion, Diary::getCreateDate);
        wrapper.orderByDesc(Diary::getCreateDate);
        List<Diary> diaries = diaryMapper.selectList(wrapper);

        // 各情绪总分布
        java.util.Map<String, Integer> distribution = new java.util.LinkedHashMap<>();
        // 按月趋势：{ "2026-03": { "开心": 3, "平静": 2, ... }, ... }
        java.util.Map<String, java.util.Map<String, Integer>> monthly = new java.util.TreeMap<>();

        java.text.SimpleDateFormat monthFmt = new java.text.SimpleDateFormat("yyyy-MM");
        for (Diary d : diaries) {
            String emo = d.getEmotion();
            if (emo == null || emo.trim().isEmpty()) continue;
            emo = emo.trim();
            distribution.merge(emo, 1, Integer::sum);
            String month = monthFmt.format(d.getCreateDate());
            monthly.computeIfAbsent(month, k -> new java.util.HashMap<>()).merge(emo, 1, Integer::sum);
        }

        // 按时间正序排月（TreeMap 默认升序）
        java.util.List<java.util.Map<String, Object>> timeline = new java.util.ArrayList<>();
        for (java.util.Map.Entry<String, java.util.Map<String, Integer>> e : monthly.entrySet()) {
            java.util.Map<String, Object> item = new java.util.HashMap<>();
            item.put("month", e.getKey());
            item.put("emotions", e.getValue());
            timeline.add(item);
        }

        int total = diaries.size();
        java.util.Map<String, Object> result = new java.util.HashMap<>();
        result.put("total", total);
        result.put("distribution", distribution);
        result.put("timeline", timeline);
        return Result.success(result);
    }

    // ===== P3.3 情绪持久化 =====
    
    @Override
    public Result updateEmotion(String emotion, Integer intensity, String triggerDiaryId) {
        SysUser user = UserThreadLocal.get();
        if (user == null) return Result.fail(403, "未登录");
        
        com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<EmotionState> wrapper =
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>();
        wrapper.eq(EmotionState::getUserId, user.getId());
        EmotionState existing = emotionStateMapper.selectOne(wrapper);
        
        if (existing == null) {
            EmotionState state = new EmotionState();
            state.setUserId(user.getId());
            state.setEmotion(emotion != null ? emotion : "默认");
            state.setIntensity(intensity != null ? intensity : 5);
            state.setTriggerDiaryId(triggerDiaryId);
            state.setUpdateTime(System.currentTimeMillis());
            emotionStateMapper.insert(state);
        } else {
            EmotionState update = new EmotionState();
            update.setEmotion(emotion != null ? emotion : existing.getEmotion());
            update.setIntensity(intensity != null ? intensity : existing.getIntensity());
            update.setTriggerDiaryId(triggerDiaryId);
            update.setUpdateTime(System.currentTimeMillis());
            com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<EmotionState> updateWrapper =
                    new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<>();
            updateWrapper.eq(EmotionState::getUserId, user.getId());
            emotionStateMapper.update(update, updateWrapper);
        }
        
        log.info("用户 {} 情绪状态已更新: {}", user.getId(), emotion);
        return Result.success(null);
    }
    
    @Override
    public Result getCurrentEmotion() {
        SysUser user = UserThreadLocal.get();
        if (user == null) return Result.fail(403, "未登录");
        
        com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<EmotionState> wrapper =
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<>();
        wrapper.eq(EmotionState::getUserId, user.getId());
        EmotionState state = emotionStateMapper.selectOne(wrapper);
        
        if (state == null) {
            java.util.Map<String, Object> data = new java.util.HashMap<>();
            data.put("emotion", "默认");
            data.put("intensity", 5);
            return Result.success(data);
        }
        
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("emotion", state.getEmotion());
        data.put("intensity", state.getIntensity());
        data.put("triggerDiaryId", state.getTriggerDiaryId());
        data.put("updateTime", state.getUpdateTime());
        return Result.success(data);
    }
}
