package com.mszlu.blog.service.ai;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 上下文预算账本：给一组消息套一个 token 上限，超了从最旧的历史开始丢，并且<b>留下裁剪信号</b>。
 *
 * <p><b>它替代的是什么</b>：原来 {@code DiaryChatMemory} 用「最多保留最近 5 轮」硬切。
 * 那个规则能挡住"聊 50 轮 token 爆炸"，但挡不住另一种更常见的情况——
 * 用户把一整篇几千字的日记粘进来，单条消息就顶满了预算，而 5 轮规则一条都不会裁。
 * 所以需要的是<b>按预算裁</b>，而不是按条数裁。两者不冲突：条数规则作为第一道粗筛保留。
 *
 * <p><b>为什么必须留信号</b>：直接把旧消息删掉，模型看到的是一个"完整的对话"，
 * 于是它会以为自己记得更早的事，然后在被问到细节时编。所以裁剪时插一条 system 消息明说
 * "更早的部分没放进来，别装记得"。这一条比省下来的那点 token 值钱得多——
 * 前者是行为约束，后者只是成本。
 *
 * <p><b>三条硬规则</b>（都由测试钉住）：
 * <ol>
 *   <li>首条 system 永远保留。它是人设和红线，裁掉就不是这个角色了，比超预算更糟。</li>
 *   <li>末条（当前用户消息）永远保留。裁掉它模型就不知道该回答什么。</li>
 *   <li>只整条丢弃，绝不截半句。半句话会让模型接着残句往下想，
 *       而"少了三条消息"至少是个能被告知的事实。</li>
 * </ol>
 *
 * <p>纯函数，不读时钟、不读配置、不发请求。所以它能被单测精确断言，
 * 也能在 {@link PromptEvalRecorder} 记录之前就拿到确定的数字。
 */
public final class PromptBudget {

    /** 裁剪提示固定句式。放在这里而不是调用方，是为了让"信号文案"只有一处可改 */
    private static final String NOTICE_TEMPLATE =
            "【上文已节选】更早的 %d 条对话因为长度限制没有放进这次上下文。"
                    + "你看不到那部分，不要假设自己记得；对方提到你没见过的事就直接问，不要编。";

    private PromptBudget() {
    }

    /** 裁剪结果。字段全部只读，因为一份结果会被调用方拿去记录和断言 */
    public static final class Result {

        private final List<AiMessage> messages;
        private final int beforeTokens;
        private final int afterTokens;
        private final int droppedMessages;
        private final boolean trimmed;
        private final boolean overBudget;

        Result(List<AiMessage> messages, int beforeTokens, int afterTokens,
               int droppedMessages, boolean trimmed, boolean overBudget) {
            this.messages = Collections.unmodifiableList(messages);
            this.beforeTokens = beforeTokens;
            this.afterTokens = afterTokens;
            this.droppedMessages = droppedMessages;
            this.trimmed = trimmed;
            this.overBudget = overBudget;
        }

        /** 可以直接发给上游的消息列表 */
        public List<AiMessage> messages() {
            return messages;
        }

        public int beforeTokens() {
            return beforeTokens;
        }

        public int afterTokens() {
            return afterTokens;
        }

        public int droppedMessages() {
            return droppedMessages;
        }

        /** 是否发生了裁剪（用于决定要不要打日志/上报） */
        public boolean trimmed() {
            return trimmed;
        }

        /**
         * 连「首条 + 裁剪提示 + 末条」都放不下。这时<b>不要静默继续</b>：
         * 调用方必须自己决定降级方式（拒绝本轮 / 提示用户缩短输入 / 换更大的模型），
         * 因为再往下裁就只剩人设和一句话，回答质量已经不可控了。
         */
        public boolean overBudget() {
            return overBudget;
        }
    }

    /**
     * 把消息列表裁到预算内。
     *
     * @param messages     原始消息（约定：首条是 system 人设，末条是当前用户消息）
     * @param budgetTokens token 上限。<= 0 视为配置错误，原样返回并标记 overBudget
     */
    public static Result fit(List<AiMessage> messages, int budgetTokens) {
        if (messages == null || messages.isEmpty()) {
            return new Result(new ArrayList<>(), 0, 0, 0, false, false);
        }
        int before = TokenEstimator.ofAll(messages);
        if (budgetTokens <= 0) {
            // 配置错的时候最危险的做法是"当成无限预算"——那会在线上悄悄不裁。
            // 原样返回 + 标记，让调用方看见。
            return new Result(new ArrayList<>(messages), before, before, 0, false, true);
        }
        if (before <= budgetTokens) {
            return new Result(new ArrayList<>(messages), before, before, 0, false, false);
        }

        // 首尾受保护；只有中间的对话历史可裁
        AiMessage head = messages.get(0);
        int lastIdx = messages.size() - 1;
        if (lastIdx == 0) {
            // 只有一条消息且超预算：没有可裁的东西，只能标记
            return new Result(new ArrayList<>(messages), before, before, 0, false, true);
        }
        AiMessage tail = messages.get(lastIdx);
        List<AiMessage> middle = new ArrayList<>(messages.subList(1, lastIdx));

        int protectedTokens = TokenEstimator.ofAll(Arrays.asList(head, tail));

        // 先算"一条历史都不留"的下界，用来判断到底能不能救
        int floor = protectedTokens + noticeTokens(middle.size());
        if (floor > budgetTokens) {
            // 连只留首尾都超预算：把中间全丢，仍如实标记 overBudget
            List<AiMessage> out = new ArrayList<>();
            out.add(head);
            if (!middle.isEmpty()) {
                out.add(new AiMessage("system", String.format(NOTICE_TEMPLATE, middle.size())));
            }
            out.add(tail);
            int after = TokenEstimator.ofAll(out);
            return new Result(out, before, after, middle.size(), !middle.isEmpty(), true);
        }

        // 从最旧的一对（user + assistant）开始丢。成对丢是因为留着孤立的 assistant 消息，
        // 模型会看到"她说过话但没人问她"——那比缺上下文更容易让它跑偏。
        List<AiMessage> kept = new ArrayList<>(middle);
        int dropped = 0;
        // 注意这里是循环计账：提示文案里的条数会随着丢弃数变长（"2 条" → "12 条"），
        // 所以每轮都按当前 dropped 重算提示的 token，否则最后会差几个 token 悄悄超预算。
        int total = protectedTokens + TokenEstimator.ofAll(kept) + noticeTokens(dropped);
        while (total > budgetTokens && !kept.isEmpty()) {
            if (kept.size() >= 2) {
                kept.remove(0);
                kept.remove(0);
                dropped += 2;
            } else {
                kept.remove(0);
                dropped++;
            }
            // 每条都重算：kept 最多几十条，这点开销远小于把它写错的代价
            total = protectedTokens + TokenEstimator.ofAll(kept) + noticeTokens(dropped);
        }

        List<AiMessage> out = new ArrayList<>();
        out.add(head);
        if (dropped > 0) {
            out.add(new AiMessage("system", String.format(NOTICE_TEMPLATE, dropped)));
        }
        out.addAll(kept);
        out.add(tail);

        int after = TokenEstimator.ofAll(out);
        // 丢到只剩首尾时提示文案变短，after 可能刚好达标；若仍超标说明预算确实定得太小，
        // 如实标记而不是继续硬裁——再裁就只剩人设和一句话了。
        return new Result(out, before, after, dropped, dropped > 0, after > budgetTokens);
    }

    /**
     * 提示消息的 token 成本；没丢东西时不插提示，成本为 0。
     *
     * <p>必须连 role 一起算。第一版只算了文案本身，结果循环里记的账比最终列表少 2 个 token
     * （{@code "system"} 值 2），于是出现"账上说达标了、实际差 2 个"。这是被
     * {@code PromptBudgetTest#overBudget_trimsUntilUnderBudget} 抓出来的：
     * 记的账和实际列表必须是同一个数，否则预算形同虚设。
     */
    private static int noticeTokens(int dropped) {
        if (dropped <= 0) {
            return 0;
        }
        return TokenEstimator.of("system") + TokenEstimator.of(String.format(NOTICE_TEMPLATE, dropped));
    }
}
