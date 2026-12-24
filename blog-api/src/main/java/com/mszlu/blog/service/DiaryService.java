package com.mszlu.blog.service;

import com.mszlu.blog.vo.Result;
import com.mszlu.blog.vo.params.ChatTurn;
import com.mszlu.blog.vo.params.CompanionParam;
import com.mszlu.blog.vo.params.DiaryParam;
import com.mszlu.blog.vo.params.DiarySearchParam;
import com.mszlu.blog.vo.params.HeartItem;

import java.util.List;

/**
 * 日记服务接口
 */
public interface DiaryService {

    /** 保存或更新日记 */
    Result save(DiaryParam param);

    /** 获取日记列表（分页）；type 为 null=全部，day=普通日记，dream=梦境日记 */
    Result list(int page, int pageSize, String type);

    Result search(DiarySearchParam query);

    /** 当前用户普通日记（type=day）总数，me 页票根用 */
    Result count();

    /** 保存一篇梦境日记（type=dream），并返回 Madeline 读完梦后的感受回应 */
    Result saveDream(DiaryParam param);

    /** Badeline 夜话：她读你写下的梦，用影子视角回应；message 为空时由她先开口评论这个梦 */
    Result dreamNightTalk(String dreamId, String message, List<ChatTurn> history);

    /**
     * 梦境夜话流式版：SSE 帧 emotion / delta / done / error。
     * 与阻塞版共用提示词构建（buildDreamNightCtx），避免两套口径漂移。
     */
    void dreamNightTalkStream(String dreamId, String message, List<ChatTurn> history,
                              jakarta.servlet.http.HttpServletResponse response);

    /** 日记伴侣：根据草稿片段获得 Madeline 的反馈 */
    Result companion(String draftSnippet);

    /** 日记伴侣流式版（v1 扩展）：多轮会话记忆 + 实时中断 + 双模态情绪 + 人格检查 + 全链路日志 */
    void companionStream(CompanionParam param, jakarta.servlet.http.HttpServletResponse response);

    /**
     * 断流续读：把 afterSeq 之后的已下发帧补发一遍。
     *
     * @param turnId   客户端上一轮记住的轮次，用来防止把两轮不同的回复拼成一段；可空
     * @param afterSeq 已收到的最大帧序号，0 表示从头
     */
    void companionReplay(String userId, String sessionId, Integer turnId, int afterSeq,
                         jakarta.servlet.http.HttpServletResponse response);

    /** 获取日记详情 */
    Result getById(String diaryId);

    /** 删除日记 */
    Result delete(String diaryId);

    /** 每日明信片：获取今天的开场留言 */
    Result dailyPostcard();

    /** Madeline 主动冒泡 */
    Result bubble();

    /** 保存成功：Madeline 对这篇日记做一句总结 */
    Result summary(DiaryParam param);

    /** 快照明信片：Madeline 对这段时间日记的感言 */
    Result snapReflect(DiaryParam param);

    /** 情绪分析：AI 对日记内容的详细情绪分析 */
    Result emotionAnalyze(DiaryParam param);

    /** 最近情绪画像：给次日对话、主动关怀等场景用的文字描述，没有则返回空串 */
    String recentEmotionNote(String userId);

    /** Oshiro 旅馆聊天 */
    Result oshiroChat(String message, List<String> history);

    /** Badeline 影子聊天：自适应人格（方案C 关系状态 + 四旋钮），hearts 为前端心之水晶；返回 message / emotion(立绘情绪标记，可为空) / stage */
    Result badelineChat(String message, List<ChatTurn> history, List<HeartItem> hearts);

    /**
     * Badeline 影子聊天流式版：SSE 帧 emotion / delta / done / error。
     * 准备工作每次请求现算，与阻塞版共用同一套逻辑。
     */
    void badelineChatStream(String message, List<ChatTurn> history, List<HeartItem> hearts,
                            jakarta.servlet.http.HttpServletResponse response);

    Result featherKeyword();

    /** 心之水晶：一天一颗（服务端按 user_id + 自然日幂等），颜色只看当天日记的情绪标注 */
    Result heartCrystal();

    /** 情绪统计：各情绪出现次数 + 按月趋势（仅普通日记） */
    Result emotionStats();

    /** P3.3 新增：更新 Madeline 情绪状态 */
    Result updateEmotion(String emotion, Integer intensity, String triggerDiaryId);

    /** P3.3 新增：获取当前 Madeline 情绪状态 */
    Result getCurrentEmotion();
}
