package com.mszlu.blog.service.ai.madeline;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.mszlu.blog.dao.pojo.SysUser;
import com.mszlu.blog.service.ai.AgentDecision;
import com.mszlu.blog.service.ai.AgentLoopGuard;
import com.mszlu.blog.service.ai.AiClient;
import com.mszlu.blog.service.ai.AiMessage;
import com.mszlu.blog.service.ai.PromptBuilder;
import com.mszlu.blog.utils.EmotionKeys;
import com.mszlu.blog.utils.UserThreadLocal;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Madeline agent 引擎：工具循环（刹车见 {@link AgentLoopGuard}）。
 * 循环：LLM 决策 JSON（tool / reply）→ 执行工具回注上下文 → 终态 reply 真流式生成正文。
 * SSE 事件帧：step（步骤播报）/ notice（降级告知）/ emotion（情绪）/ delta（正文增量）/
 * result（polish 卡片数据）/ done / error。
 * 一期工具：polishText（评估润色，不写库）。
 */
@Component
@Slf4j
public class MadelineAgentEngine {

    /**
     * 连续相同工具调用的中断阈值。
     * 到 2 次先注入纠正提示（便宜的 L1 降级），到 3 次才判定空转中断——
     * 直接杀太粗暴：模型收到"你已经用同样参数试过了"大多会自己换方案。
     */
    private static final int STAGNANT_REPEAT_LIMIT = 3;

    /**
     * 启动一次工具所需的最小剩余墙钟（毫秒）。
     * 剩余时间不足就不启动工具，直接降级开口——否则工具跑完墙钟也到点了，
     * 前面几步全部白干，用户最后一帧都收不到。
     */
    private static final long TOOL_MIN_BUDGET_MS = 6_000L;

    /** 寒暄类消息白名单：命中则不进决策循环（见 needsDecisionLoop） */
    private static final Set<String> GREETING_TOKENS = Set.of(
            "你好", "您好", "在吗", "在么", "hi", "hello", "hey", "早", "早上好",
            "晚安", "谢谢", "谢啦", "哈哈", "嗯", "哦", "好", "ok", "好的");

    /** 路由跳过决策循环时给终态回复的要点：明确禁用工具，否则 reply 阶段仍可能想调工具 */
    private static final String NO_TOOL_PLAN = "对方只是寒暄或一句话，直接用一两句话自然回应，不要调用任何工具";

    /** 消息长度超过此值一律进决策循环：宁可多一次调用，也不能把真正的需求误判成寒暄 */
    private static final int ROUTE_LENGTH_THRESHOLD = 12;

    @Autowired
    private AiClient aiClient;

    @Autowired
    private PolishTextTool polishTextTool;

    public void run(String userMessage, HttpServletResponse response) {
        SysUser user = UserThreadLocal.get();
        if (user == null || userMessage == null || userMessage.trim().isEmpty()) {
            writeJsonError(response, 400, "消息为空");
            return;
        }
        String userId = user.getId();
        String trimmed = userMessage.trim();

        response.setContentType("text/event-stream;charset=UTF-8");
        response.setHeader("Cache-Control", "no-cache");
        response.setHeader("X-Accel-Buffering", "no");

        List<AiMessage> messages = new ArrayList<>();
        messages.add(new AiMessage("system", PromptBuilder.madelineAgent()));
        messages.add(new AiMessage("user", trimmed));

        JSONObject polishResult = null;  // polishText 卡片数据（推 result 事件用）
        String polishOriginal = null;    // 送润色的原文（卡片对照用）
        String plan = null;              // 终态回复要点
        String mood = "默认";
        boolean[] anyFrame = {false};    // 是否推过任何帧：一帧没推才能 reset 503

        // 四道刹车：步数 / 墙钟 / token 预算 / 无进展。单场对话一个实例。
        AgentLoopGuard guard = new AgentLoopGuard(userId);

        // ================= 任务路由：不该用 agent 的任务不进循环 =================
        // 最省事的一道防线，也是空转最主要的来源：寒暄类消息进了决策循环，
        // 模型会觉得"我什么都没干"，于是反复找一个根本不需要工具就能回答的问题。
        if (!needsDecisionLoop(trimmed)) {
            guard.stop(AgentLoopGuard.Termination.DONE);
            plan = NO_TOOL_PLAN;
        } else {
            // ================= 决策循环 =================
            try {
                while (true) {
                    AgentLoopGuard.Termination brake = guard.beforeStep();
                    if (brake != null) {
                        log.warn("agent 决策循环触发刹车 {}", guard.summary());
                        break;
                    }
                    guard.enterStep();

                    String decisionRaw = aiClient.chat(messages, true);
                    guard.recordUsage(estimateTokens(messages) + AgentLoopGuard.estimateTokens(decisionRaw));

                    AgentDecision decision = AgentDecision.parse(decisionRaw);
                    if (decision == null) {
                        // 解析降级：决策输出没法解析时不卡死，直接转 reply 开口回答
                        log.warn("agent 决策解析失败 userId={}, raw={}", userId,
                                decisionRaw == null ? "null" : decisionRaw.substring(0, Math.min(200, decisionRaw.length())));
                        plan = "直接回答对方刚才说的话";
                        guard.stop(AgentLoopGuard.Termination.DONE);
                        break;
                    }
                    // 协议比当前新：能开口但不能动手。工具调用有副作用，
                    // 拿一个自己看不懂的协议去执行，比少办一件事严重得多。
                    if (decision.futureVersion()) {
                        log.warn("agent 决策协议版本 {} 高于当前 {}，本轮禁用工具 userId={}",
                                decision.version(), AgentDecision.CURRENT_VERSION, userId);
                        plan = decision.plan() == null ? "直接回答对方刚才说的话" : decision.plan();
                        mood = normalizeMood(decision.mood());
                        guard.stop(AgentLoopGuard.Termination.DONE);
                        break;
                    }
                    // 脏取值留痕后降级：以前 action=tool 却忘了给工具名、或给了一个没实现的名字，
                    // 都会安静地落进 reply 分支，出问题时没有任何证据
                    if (decision.unknownAction() || decision.toolWithoutName()) {
                        log.warn("agent 返回未识别的决策 action={} tool={}，转直接开口 userId={}",
                                decision.action(), decision.tool(), userId);
                        plan = decision.plan() == null ? "直接回答对方刚才说的话" : decision.plan();
                        mood = normalizeMood(decision.mood());
                        guard.stop(AgentLoopGuard.Termination.DONE);
                        break;
                    }
                    if (decision.isToolCall("polishText") && polishResult == null) {
                        JSONObject args = decision.args();

                        // ④ 无进展检测：同参数重复调同一工具，先注入提示，再重复才中断。
                        //    这一层比步数上限更早发现问题（空转 2 轮可能只花 300ms），
                        //    也比直接中断更便宜（多数模型收到提示会自己换方案）。
                        String signature = "tool:polishText|args:" + args.toJSONString();
                        int repeat = guard.recordSignature(signature);
                        if (repeat >= STAGNANT_REPEAT_LIMIT) {
                            log.warn("agent 连续 {} 轮重复相同工具调用，判定空转 userId={}",
                                    repeat, userId);
                            guard.stop(AgentLoopGuard.Termination.STAGNANT);
                            break;
                        }
                        if (repeat > 1) {
                            messages.add(new AiMessage("assistant", decisionRaw));
                            messages.add(new AiMessage("user",
                                    "【系统提示】你刚刚已经用相同参数调用过 polishText，结果没有变化。"
                                            + "不要再调这个工具，直接用 reply 把你的看法说给对方听。"));
                            continue;
                        }

                        // ③ 工具预算：剩余墙钟不够跑一次工具就不启动它。
                        //    否则工具跑完时间也到点了，前面几步全白干，用户最后一帧都收不到。
                        if (guard.remainingMs() < TOOL_MIN_BUDGET_MS) {
                            log.warn("agent 剩余时间不足，跳过工具直接开口 {}", guard.summary());
                            guard.stop(AgentLoopGuard.Termination.DEADLINE);
                            plan = "告诉对方你时间有点赶，先直接给看法，别调用工具";
                            break;
                        }

                        String text = args.getString("text");
                        String style = args.getString("style");
                        // 步骤播报：她动手前的一句话，前端显示进度
                        String say = decision.say();
                        if (say != null && !say.trim().isEmpty()) {
                            try {
                                sseEvent(response, "step", "{\"say\":" + JSON.toJSONString(say.trim())
                                        + ",\"mood\":" + JSON.toJSONString(normalizeMood(decision.mood())) + "}");
                                anyFrame[0] = true;
                            } catch (Exception e) {
                                // 客户端已断开
                                log.debug("SSE step 帧写入失败，客户端可能已断开", e);
                                guard.stop(AgentLoopGuard.Termination.CLIENT_GONE);
                                return;
                            }
                        }
                        polishOriginal = text;
                        JSONObject toolOut = polishTextTool.run(text, style);
                        if (toolOut == null) {
                            // 工具失败不卡死：回注失败事实，让她用 reply 口头兜住
                            messages.add(new AiMessage("assistant", decisionRaw));
                            messages.add(new AiMessage("user",
                                    "【工具结果】polishText 这次没跑成。用 reply 跟对方说改不动的原因，或请她换一段试试，别装作改好了。"));
                        } else {
                            polishResult = toolOut;
                            messages.add(new AiMessage("assistant", decisionRaw));
                            messages.add(new AiMessage("user",
                                    "【工具结果】润色完成。问题清单：" + toolOut.getJSONArray("issues")
                                            + "\n改动说明：" + toolOut.getString("changeNote")
                                            + "\n接下来用 reply 把你的看法说给对方听，1-3 句，别复述卡片内容。"));
                        }
                        continue;
                    }
                    // reply 分支（未知工具名也落这里兜底，直接开口）
                    plan = decision.plan();
                    mood = normalizeMood(decision.mood());
                    guard.stop(AgentLoopGuard.Termination.DONE);
                    break;
                }
            } catch (Exception e) {
                guard.stop(AgentLoopGuard.Termination.ERROR);
                log.warn("agent 决策循环异常 userId={}", userId, e);
            }
        }

        log.info("agent 决策循环结束 {}", guard.summary());

        // 刹车跑完还没 reply：兜底要点，保证她一定开口
        if (plan == null) {
            plan = "告诉对方你想了想，但这事一下说不清，先聊聊再说";
        }

        // ================= 终态：真流式生成她的回复 =================
        String toolDigest = polishResult != null
                ? "润色卡片已展示在页面上。改动说明：" + polishResult.getString("changeNote")
                : null;
        List<AiMessage> replyMsgs = new ArrayList<>();
        replyMsgs.add(new AiMessage("system", PromptBuilder.madelineAgentReply(plan, toolDigest)));
        replyMsgs.add(new AiMessage("user", trimmed));

        StringBuilder full = new StringBuilder();
        boolean[] aborted = {false};
        boolean[] emotionSent = {false}; // emotion 推迟到首个 delta 一起发：流式直接失败时仍可 reset 503
        String finalMood = mood;
        String aiText;
        try {
            aiText = aiClient.streamChat(replyMsgs, delta -> {
                full.append(delta);
                try {
                    if (!emotionSent[0]) {
                        sseEvent(response, "emotion", finalMood);
                        emotionSent[0] = true;
                        anyFrame[0] = true;
                    }
                    sseEvent(response, "delta", delta);
                } catch (Exception io) {
                    aborted[0] = true;
                    throw new RuntimeException(io);
                }
            });
        } catch (Exception e) {
            log.warn("agent 终态流式异常 userId={}", userId, e);
            aiText = null;
        }
        if (aborted[0]) return; // 客户端主动断开：静默结束

        if (aiText == null || full.length() == 0) {
            // 一帧正文都没推出去
            if (!anyFrame[0]) {
                // 连 step 都没推过（决策循环全挂）：响应未提交，reset 后明确 503，前端走整段回退
                response.reset();
                writeJsonError(response, 503, "AI 暂时开小差，请稍后再试");
            } else {
                // 推过 step/emotion：无法 reset，发 error 事件让前端走回退
                try {
                    sseEvent(response, "error", "AI 暂时开小差，请稍后再试");
                } catch (Exception ignored) {
                    // 客户端已断开，无需再发
                    log.debug("SSE error 帧写入失败，客户端可能已断开", ignored);
                }
            }
            return;
        }

        // 降级必须让用户知道：静默降级是最差的一种——
        // 用户拿着不完整的答案去做决定，却以为她已经尽力了。
        // 位置放在正文推完之后：若终态流式失败会走上面的 503/error，
        // 先发 notice 再发 error 会让用户收到自相矛盾的两个信号。
        if (guard.tripped()) {
            try {
                sseEvent(response, "notice",
                        "{\"text\":" + JSON.toJSONString(degradeNote(guard.termination())) + "}");
            } catch (Exception e) {
                log.debug("notice 帧写入失败，客户端可能已断开", e);
            }
        }

        // 正文成功：推 polish 对照卡片数据（若有），再收尾
        if (polishResult != null) {
            JSONObject card = new JSONObject();
            card.put("tool", "polishText");
            card.put("original", polishOriginal);
            card.put("polished", polishResult.getString("polished"));
            card.put("issues", polishResult.getJSONArray("issues"));
            card.put("changeNote", polishResult.getString("changeNote"));
            try {
                sseEvent(response, "result", card.toJSONString());
            } catch (Exception ignored) {
                return;
            }
        }
        try {
            sseEvent(response, "done", "{\"mood\":\"" + mood + "\",\"label\":\"" + mood + "\"}");
        } catch (Exception ignored) {
            // 客户端已断开，无需再发
            log.debug("SSE done 帧写入失败，客户端可能已断开", ignored);
        }
    }

    /**
     * 任务路由：这条消息值得进决策循环吗？
     *
     * <p>不是所有消息都该过 agent loop。寒暄类消息进了循环，模型会觉得"我什么都没干"，
     * 于是反复找一个不需要工具就能回答的问题——这是空转最常见的来源，
     * 而它根本不该发生：L1 的降级手法不是"降级"，是<b>一开始就不进循环</b>。
     *
     * <p>判定刻意保守：只有"短且命中寒暄词表"才跳过，其余一律进循环。
     * 误判有内容的请求为寒暄，代价远大于多跑一次决策。
     */
    static boolean needsDecisionLoop(String message) {
        if (message == null) {
            return false;
        }
        String trimmed = message.trim();
        if (trimmed.length() > ROUTE_LENGTH_THRESHOLD) {
            return true;
        }
        // 去掉标点、空白、常见语气符号后再比对，避免"在吗？"、"你好~"漏判
        String key = trimmed.toLowerCase(Locale.ROOT)
                .replaceAll("[\\p{Punct}\\s，。！？、~～…]", "");
        if (key.isEmpty()) {
            return false;
        }
        return !GREETING_TOKENS.contains(key);
    }

    /** 估算当前上下文体积：每轮请求都要重算，因为 token 消耗按完整上下文计费，上下文膨胀本身就是风险 */
    private static int estimateTokens(List<AiMessage> messages) {
        int total = 0;
        for (AiMessage m : messages) {
            total += AgentLoopGuard.estimateTokens(m.getContent());
        }
        return total;
    }

    /** 降级告知文案：让用户知道"我说得不够全"和"系统出错"是两种完全不同的体验 */
    private static String degradeNote(AgentLoopGuard.Termination reason) {
        switch (reason) {
            case DEADLINE:
                return "这次想得有点久，我先按已经看到的说";
            case BUDGET:
            case MAX_STEPS:
                return "这段我查得比较细，先给你一个大概";
            case STAGNANT:
                return "有个地方我卡住了，先按目前了解到的说";
            default:
                return "先按现有信息回你";
        }
    }

    /** 决策 JSON 容错解析：容忍 markdown 代码块包裹、前后多余文字 */
    /** 情绪白名单归一：19 键并集 + 中文七词别名；非法值一律「默认」，输出仍是中文标签 */
    private String normalizeMood(String mood) {
        String label = EmotionKeys.madelineLabel(mood);
        return label == null ? "默认" : label;
    }

    /** 写一个 SSE 事件帧：event: <name>\n[data: ...]\n\n。多行 data 按 \n 拆分，与 diary 链路同协议。 */
    private void sseEvent(HttpServletResponse response, String event, String data) throws java.io.IOException {
        java.io.PrintWriter w = response.getWriter();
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

    /** 响应未提交前写 JSON 错误（前端据 resp.ok 走回退） */
    private void writeJsonError(HttpServletResponse response, int code, String msg) {
        try {
            response.setStatus(code);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"success\":false,\"code\":" + code + ",\"msg\":\"" + msg + "\"}");
        } catch (Exception ignored) {
            // 客户端已断开，错误帧写不出去也无法补救
            log.debug("JSON 错误帧写入失败，客户端可能已断开", ignored);
        }
    }
}
