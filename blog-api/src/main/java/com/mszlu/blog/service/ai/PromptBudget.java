package com.mszlu.blog.service.ai;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 上下文预算账本：给一组消息套一个 token 上限，超了就<b>按重要性</b>丢，并且留下裁剪信号。
 *
 * <p><b>它替代的是什么</b>：最早是「最多保留最近 5 轮」硬切。那个规则能挡住"聊 50 轮 token 爆炸"，
 * 但挡不住两件事：一是用户粘一整篇几千字的日记，单条就顶满预算，5 轮规则一条都不会裁；
 * 二是它只认新旧，不认价值——20 轮前那句"我怕冷、别推荐朝北的房子"和 3 轮前那句"嗯"待遇一样。
 *
 * <p><b>为什么"按价值丢"比"按新旧丢"好，好多少</b>：有实测数据，不是感觉。
 * {@code ContextRetentionBenchTest} 在 8 段 12 轮对话上对比过：纯按新旧丢，
 * 关键事实保留率 20.8%；换成按信号打分，64.6%；再加"丢弃前先压缩"，89.6%；
 * 最后把位置分从线性改成 U 型（开场按"最新"计分），100%。
 * 详见 {@code docs/上下文裁剪实验.md}。
 *
 * <p><b>为什么必须留信号</b>：直接把旧消息删掉，模型看到的是一个"完整的对话"，
 * 于是它会以为自己记得更早的事，然后在被问到细节时编。所以裁剪时插一条 system 消息明说
 * "更早的部分没放进来，别装记得"。这一条比省下来的那点 token 值钱得多。
 *
 * <p><b>四条硬规则</b>（都由测试钉住）：
 * <ol>
 *   <li>受保护前缀永远保留（人设，以及摘要）。摘要必须受保护——它是被压缩过的精华，
 *       信息密度高于任何一条原始历史，排在"最旧"的位置等死是纯粹的浪费。</li>
 *   <li>末条（当前用户消息）永远保留。裁掉它模型就不知道该回答什么。</li>
 *   <li>按<b>块</b>丢，不按单条丢。块 = 一条 user 加上它后面的 assistant 回复。
 *       留着孤立的 assistant 消息，模型会看到"她说过话但没人问她"。</li>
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
         * 连「受保护前缀 + 裁剪提示 + 末条」都放不下。这时<b>不要静默继续</b>：
         * 调用方必须自己决定降级方式（拒绝本轮 / 提示用户缩短输入 / 换更大的模型），
         * 因为再往下裁就只剩人设和一句话，回答质量已经不可控了。
         */
        public boolean overBudget() {
            return overBudget;
        }
    }

    /**
     * 把消息列表裁到预算内（只保护首条人设和末条当前消息）。
     *
     * @param messages     原始消息（约定：首条是 system 人设，末条是当前用户消息）
     * @param budgetTokens token 上限。<= 0 视为配置错误，原样返回并标记 overBudget
     */
    public static Result fit(List<AiMessage> messages, int budgetTokens) {
        return fit(messages, budgetTokens, 1);
    }

    /**
     * 带受保护前缀的裁剪。
     *
     * @param protectedPrefix 前多少条不可裁。1 = 只保护人设；2 = 人设 + 摘要。
     *                        摘要必须算进来：它是压缩过的历史，丢它等于把好不容易省下的信息扔掉。
     */
    public static Result fit(List<AiMessage> messages, int budgetTokens, int protectedPrefix) {
        return fit(messages, budgetTokens, protectedPrefix, true);
    }

    /**
     * 带位置策略开关的裁剪。
     *
     * <p>为什么留这个开关：{@code uShapedPosition=false} 复刻的是改造前的行为（位置分单调递增，
     * 第一块因为"最旧"而第一个被丢）。基准要能同时跑新旧两版，才能证明改动真的有效，
     * 否则"改进后更好"只是一句没有对照的话。这个开关不是评测专用代码——
     * 线上真出问题时，把它翻成 false 就是回滚路径。
     *
     * @param uShapedPosition true = U 型位置分（开场与最新同等重要），false = 旧的线性位置分
     */
    static Result fit(List<AiMessage> messages, int budgetTokens, int protectedPrefix,
                      boolean uShapedPosition) {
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

        int lastIdx = messages.size() - 1;
        if (lastIdx == 0) {
            // 只有一条消息且超预算：没有可裁的东西，只能标记
            return new Result(new ArrayList<>(messages), before, before, 0, false, true);
        }

        // 前缀受保护，末条受保护，中间可裁。protectedPrefix 至少要留一条人设，
        // 也不能把末条也圈进前缀（那样就没有当前消息了）
        int prefixLen = Math.max(1, Math.min(protectedPrefix, lastIdx));
        List<AiMessage> prefix = new ArrayList<>(messages.subList(0, prefixLen));
        AiMessage tail = messages.get(lastIdx);
        List<AiMessage> middle = new ArrayList<>(messages.subList(prefixLen, lastIdx));

        int protectedTokens = TokenEstimator.ofAll(prefix) + TokenEstimator.of(tail.getRole())
                + TokenEstimator.of(tail.getContent());

        // 先算"一条历史都不留"的下界，用来判断到底能不能救
        int floor = protectedTokens + noticeTokens(middle.size());
        if (floor > budgetTokens) {
            // 连只留前缀都超预算：把中间全丢，仍如实标记 overBudget
            List<AiMessage> out = new ArrayList<>(prefix);
            if (!middle.isEmpty()) {
                out.add(new AiMessage("system", String.format(NOTICE_TEMPLATE, middle.size())));
            }
            out.add(tail);
            int after = TokenEstimator.ofAll(out);
            return new Result(out, before, after, middle.size(), !middle.isEmpty(), true);
        }

        List<List<AiMessage>> blocks = splitIntoBlocks(middle);
        // 每个块的分数：位置分（越新越高）+ 是否交代了长期事实。
        // 打分只看通用信号，不看调用方给什么——这样它在上线后遇到没见过的对话也照常工作。
        int[] bonus = new int[blocks.size()];
        int[] positionScore = new int[blocks.size()];
        int cursor = 0;
        for (int i = 0; i < blocks.size(); i++) {
            List<AiMessage> b = blocks.get(i);
            cursor += b.size();
            int best = 0;
            for (AiMessage m : b) {
                best = Math.max(best, ContextSignal.importanceBonus(m));
            }
            bonus[i] = best;
            positionScore[i] = cursor * 2;
        }
        // 开场块按"最新"算分，而不是按"最旧"。
        // 位置分隐含一个假设：越新越重要。它在**第一条用户消息**上完全失效——对话开场恰恰是
        // 用户交代"我是谁、现在什么状况"的地方，信息密度和后面的日常闲聊不是一个量级。
        // 基准上这一段直接决定 10 个百分点：不加这条，含"它叫豆豆"的开场块分数为 0，
        // 第一个被丢；加了之后关键事实保留率 89.6% -> 100%（见 docs/上下文裁剪实验.md）。
        // 注意是提权不是免疫：开场块和最新块同分，预算真不够时照样会被丢。
        //
        // 只认"第一个含 user 的块"。protectedPrefix=1 时 blocks[0] 是摘要块（system），
        // 摘要的自成一块、不该沾这个光——它受不受保护由 protectedPrefix 说了算，
        // 混进来会让 PromptBudgetTest#summary_isNotSpecial_unlessDeclaredProtected 失效。
        int openingBlock = -1;
        for (int i = 0; i < blocks.size() && openingBlock < 0; i++) {
            for (AiMessage m : blocks.get(i)) {
                if ("user".equals(m.getRole())) {
                    openingBlock = i;
                    break;
                }
            }
        }
        int[] scores = new int[blocks.size()];
        int newest = blocks.isEmpty() ? 0 : positionScore[blocks.size() - 1];
        for (int i = 0; i < blocks.size(); i++) {
            scores[i] = positionScore[i] + bonus[i];
        }
        if (uShapedPosition && openingBlock >= 0) {
            scores[openingBlock] = Math.max(scores[openingBlock], newest + bonus[openingBlock]);
        }

        // 从低分块开始丢。注意每轮都要重算提示的 token（里面的条数会随丢弃数变长），
        // 否则最后会差几个 token 悄悄超预算。
        boolean[] dropped = new boolean[blocks.size()];
        int droppedCount = 0;
        int total = protectedTokens + TokenEstimator.ofAll(middle) + noticeTokens(middle.size());
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < blocks.size(); i++) {
            order.add(i);
        }
        order.sort((a, b) -> Integer.compare(scores[a], scores[b]));

        for (int k = 0; k < order.size() && total > budgetTokens; k++) {
            int bi = order.get(k);
            dropped[bi] = true;
            droppedCount += blocks.get(bi).size();
            total = protectedTokens + tokensOfKept(blocks, dropped) + noticeTokens(droppedCount);
        }

        List<AiMessage> out = new ArrayList<>(prefix);
        if (droppedCount > 0) {
            out.add(new AiMessage("system", String.format(NOTICE_TEMPLATE, droppedCount)));
        }
        for (int i = 0; i < blocks.size(); i++) {
            if (!dropped[i]) {
                out.addAll(blocks.get(i));
            }
        }
        out.add(tail);

        int after = TokenEstimator.ofAll(out);
        // 丢到只剩前缀时提示文案变短，after 可能刚好达标；若仍超标说明预算确实定得太小，
        // 如实标记而不是继续硬裁——再裁就只剩人设和一句话了。
        return new Result(out, before, after, droppedCount, droppedCount > 0, after > budgetTokens);
    }

    /**
     * 把中间的历史切成块：一块从一条 user 开始，到下一个 user 之前结束。
     *
     * <p>开头如果就是 assistant（上一轮被截掉了 user），它单独并入第一块，
     * 避免留下"她说过话但没人问她"的孤立消息。
     */
    private static List<List<AiMessage>> splitIntoBlocks(List<AiMessage> middle) {
        List<List<AiMessage>> blocks = new ArrayList<>();
        List<AiMessage> cur = null;
        for (AiMessage m : middle) {
            boolean startsBlock = m != null && "user".equals(m.getRole());
            if (startsBlock || cur == null) {
                cur = new ArrayList<>();
                blocks.add(cur);
            }
            cur.add(m);
        }
        return blocks;
    }

    private static int tokensOfKept(List<List<AiMessage>> blocks, boolean[] dropped) {
        List<AiMessage> kept = new ArrayList<>();
        for (int i = 0; i < blocks.size(); i++) {
            if (!dropped[i]) {
                kept.addAll(blocks.get(i));
            }
        }
        return TokenEstimator.ofAll(kept);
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
