package com.mszlu.blog.controller;

import com.mszlu.blog.dao.pojo.SysUser;
import com.mszlu.blog.service.DiaryService;
import com.mszlu.blog.service.diarychat.DiaryChatLogService;
import com.mszlu.blog.utils.UserThreadLocal;
import com.mszlu.blog.vo.Result;
import com.mszlu.blog.vo.params.BadelineChatParam;
import com.mszlu.blog.vo.params.CompanionParam;
import com.mszlu.blog.vo.params.DiaryParam;
import com.mszlu.blog.vo.params.DiarySearchParam;
import com.mszlu.blog.vo.params.DreamNightParam;
import com.mszlu.blog.vo.params.OshiroChatParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("diary")
public class DiaryController {

    @Autowired
    private DiaryService diaryService;

    @Autowired
    private DiaryChatLogService chatLogService;

    @PostMapping
    public Result save(@RequestBody DiaryParam param) {
        return diaryService.save(param);
    }

    /** 日记伴侣：根据草稿片段获得 Madeline 的反馈 */
    @PostMapping("companion")
    public Result companion(@RequestBody CompanionParam param) {
        return diaryService.companion(param.getDraft());
    }

    /**
     * 日记伴侣流式版：SSE（text/event-stream）边生成边推。
     * 事件帧：emotion（情绪）/ delta（文本增量）/ done（结束，带元信息）/ error（异常）。
     * 用 POST + body 传草稿，避免长草稿进 URL 被截断或进 access log。
     * v1 扩展：支持多轮会话记忆（sessionId）、实时中断（interrupt=true）、打字轨迹信号（typingSignal）、羽毛联动（featherTriggered）。
     */
    @PostMapping(value = "companion/stream")
    public void companionStream(@RequestBody CompanionParam param,
                                jakarta.servlet.http.HttpServletResponse response) {
        diaryService.companionStream(param, response);
    }

    /**
     * 断流续读：网络抖动后客户端带着 afterSeq 回来，只补它没收到的那部分。
     *
     * <p>用 GET 而不是 POST：它不产生新内容、可以重复调用，而且换成原生 EventSource 时
     * 浏览器自动重连只会发 GET。
     *
     * <p>拿不到当前用户直接 401，不返回 Result：这是 SSE 端点，
     * 返回 JSON 会让只认 text/event-stream 的客户端触发 406（同 RoundtableController 的坑）。
     */
    @GetMapping("companion/stream/replay")
    public void companionReplay(@RequestParam String sessionId,
                                @RequestParam(required = false) Integer turnId,
                                @RequestParam(defaultValue = "0") int afterSeq,
                                jakarta.servlet.http.HttpServletResponse response) {
        SysUser me = UserThreadLocal.get();
        if (me == null) {
            response.setStatus(401);
            return;
        }
        diaryService.companionReplay(String.valueOf(me.getId()), sessionId, turnId, afterSeq, response);
    }

    /** 书架查找，关键词只放在请求体中。 */
    @PostMapping("/search")
    public Result search(@RequestBody DiarySearchParam query) {
        return diaryService.search(query);
    }

    /** 获取日记列表（真分页）；type=day 普通日记 / type=dream 梦境日记，不传则全部 */
    @GetMapping("list")
    public Result list(@RequestParam(defaultValue = "1") int page,
                       @RequestParam(defaultValue = "10") int pageSize,
                       @RequestParam(required = false) String type) {
        return diaryService.list(page, pageSize, type);
    }

    /** 当前用户普通日记总数（轻量 count，不拉列表） */
    @GetMapping("count")
    public Result count() {
        return diaryService.count();
    }

    /** 获取日记详情（只能读自己的日记） */
    @GetMapping("detail")
    public Result getById(@RequestParam String diaryId) {
        return diaryService.getById(diaryId);
    }

    /** 删除日记 */
    @DeleteMapping
    public Result delete(@RequestParam String diaryId) {
        return diaryService.delete(diaryId);
    }

    /** 每日明信片开场 */
    @GetMapping("daily-postcard")
    public Result dailyPostcard() {
        return diaryService.dailyPostcard();
    }

    /** Madeline 主动冒泡 */
    @GetMapping("bubble")
    public Result bubble() {
        return diaryService.bubble();
    }

    /** 保存成功后的日记总结 */
    @PostMapping("summary")
    public Result summary(@RequestBody DiaryParam param) {
        return diaryService.summary(param);
    }

    /** 快照明信片：Madeline 对这段时间日记的感言 */
    @PostMapping("snap-reflect")
    public Result snapReflect(@RequestBody DiaryParam param) {
        return diaryService.snapReflect(param);
    }

    /** 情绪分析：AI 对日记内容的详细情绪分析 */
    @PostMapping("emotion-analyze")
    public Result emotionAnalyze(@RequestBody DiaryParam param) {
        return diaryService.emotionAnalyze(param);
    }

    /** Oshiro 旅馆聊天 */
    @PostMapping("oshiro-chat")
    public Result oshiroChat(@RequestBody OshiroChatParam param) {
        return diaryService.oshiroChat(param.getMessage(), param.getHistory());
    }

    /** 羽毛关键词提取 */
    @GetMapping("feather-keyword")
    public Result featherKeyword() {
        return diaryService.featherKeyword();
    }

    /** A vote is scoped to the authenticated account, session and delivered reply. */
    @PostMapping("companion/feedback")
    public Result companionFeedback(@RequestBody java.util.Map<String, String> body) {
        String sessionId = body.get("sessionId");
        String feedback = body.get("feedback");
        SysUser me = UserThreadLocal.get();
        if (me == null) return Result.fail(401, "Unauthorized");
        long replyId;
        try {
            replyId = Long.parseLong(body.get("replyId"));
        } catch (NumberFormatException e) {
            return Result.fail(400, "Invalid replyId");
        }
        if (replyId <= 0 || sessionId == null || sessionId.trim().isEmpty()
                || !("👍".equals(feedback) || "👎".equals(feedback))) {
            return Result.fail(400, "Invalid feedback");
        }
        String reason = body.get("reason");
        if (reason != null && !("too_long".equals(reason) && "👎".equals(feedback))) {
            return Result.fail(400, "Invalid feedback reason");
        }
        if (!chatLogService.recordFeedback(me.getId(), sessionId, replyId, feedback, reason)) {
            return Result.fail(404, "Reply unavailable");
        }
        return Result.success(null);
    }

    /** 心之水晶：一天一颗（服务端按 user_id + 自然日幂等），颜色只看当天日记的情绪标注 */
    @GetMapping("heart-crystal")
    public Result heartCrystal() {
        return diaryService.heartCrystal();
    }

    /** 梦境日记：保存一个梦（与普通日记分开），返回 Madeline 读完梦的感受回应 */
    @PostMapping("dream")
    public Result saveDream(@RequestBody DiaryParam param) {
        return diaryService.saveDream(param);
    }

    /** Badeline 夜话：她在梦里读你的梦，用影子视角回应 */
    @PostMapping("dream-night-talk")
    public Result dreamNightTalk(@RequestBody DreamNightParam param) {
        return diaryService.dreamNightTalk(param.getDreamId(), param.getMessage(), param.getHistory());
    }

    /**
     * 梦境夜话流式版：SSE 边生成边推，与阻塞版返回文案一致。
     * 事件帧：emotion（情绪，可能缺席）/ delta（文本增量）/ done（含 dreamId）/ error（失败）。
     */
    @PostMapping("dream-night-talk/stream")
    public void dreamNightTalkStream(@RequestBody DreamNightParam param,
                                     jakarta.servlet.http.HttpServletResponse response) {
        diaryService.dreamNightTalkStream(param.getDreamId(), param.getMessage(), param.getHistory(), response);
    }

    /** Badeline 影子聊天 */
    @PostMapping("badeline-chat")
    public Result badelineChat(@RequestBody BadelineChatParam param) {
        return diaryService.badelineChat(param.getMessage(), param.getHistory(), param.getHearts());
    }

    /**
     * Badeline 影子聊天流式版：SSE（text/event-stream）边生成边推。
     * 事件帧：emotion（情绪，可能缺席）/ delta（文本增量）/ done（结束元信息）/ error（失败）。
     */
    @PostMapping(value = "badeline-chat/stream")
    public void badelineChatStream(@RequestBody BadelineChatParam param,
                                   jakarta.servlet.http.HttpServletResponse response) {
        diaryService.badelineChatStream(param.getMessage(), param.getHistory(), param.getHearts(), response);
    }

    /** 情绪统计：各情绪分布 + 按月趋势 */
    @GetMapping("emotion-stats")
    public Result emotionStats() {
        return diaryService.emotionStats();
    }

    /** P3.3 新增：更新用户的 Madeline 情绪状态 */
    @PostMapping("emotion/update")
    public Result updateEmotion(@RequestBody java.util.Map<String, Object> body) {
        String emotion = (String) body.get("emotion");
        Integer intensity = body.get("intensity") != null ? (Integer) body.get("intensity") : 5;
        String triggerDiaryId = (String) body.get("triggerDiaryId");
        return diaryService.updateEmotion(emotion, intensity, triggerDiaryId);
    }

    /** P3.3 新增：获取用户的 Madeline 当前情绪状态 */
    @GetMapping("emotion/current")
    public Result getCurrentEmotion() {
        return diaryService.getCurrentEmotion();
    }
}
