package com.mszlu.blog.service.ai;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 上下文裁剪基准：把「裁完还剩多少关键信息」变成能比较的数。
 *
 * <p><b>为什么要它</b>：在没有这个基准之前，"上下文管理做得好不好"只能靠感觉说。
 * 说"我加了预算账本"是一回事，说"关键事实保留率从 62% 到 96%"是另一回事——
 * 后者才经得起追问，也才能拿来判断一次改动到底是改好了还是改坏了。
 *
 * <p><b>怎么保证不糊弄自己</b>：
 * <ol>
 *   <li>探针（关键事实的字符串）只存在于数据集里，裁剪策略<b>看不到</b>它们。
 *       策略能用的只有通用信号（"我叫""我怕""别劝我"这类句式），
 *       所以它是在真实条件下作答，不是在抄答案。</li>
 *   <li>所有策略裁到<b>同一个预算</b>。否则"保留得多"可能只是"塞得多"。</li>
 *   <li>全部确定性计算：不调模型、不读时钟、不用随机数。同一份代码永远得出同一个数。</li>
 * </ol>
 *
 * <p><b>这个基准测不到什么</b>：它测"信息还在不在上下文里"，不测"模型用得好不好"。
 * 关键词还在但前后文断掉的情况，它算存活。所以它给的是<b>上界</b>：
 * 真实表现只会更低，不会更高。
 */
public final class ContextRetentionBench {

    /** 探针：一个必须被记住的关键事实 */
    public static final class Probe {
        public final String text;
        /** fact / pref / event / emotion */
        public final String kind;
        public final int weight;
        public final String note;

        Probe(String text, String kind, int weight, String note) {
            this.text = text;
            this.kind = kind;
            this.weight = weight;
            this.note = note;
        }
    }

    /** 一段基准对话 */
    public static final class CaseData {
        public final String id;
        public final String desc;
        public final List<AiMessage> turns;
        public final List<Probe> probes;

        CaseData(String id, String desc, List<AiMessage> turns, List<Probe> probes) {
            this.id = id;
            this.desc = desc;
            this.turns = turns;
            this.probes = probes;
        }
    }

    /** 一次裁剪的产物 */
    public static final class Outcome {
        public final List<AiMessage> messages;
        public final int tokens;
        public final int droppedMessages;
        /** 裁剪过程中生成的摘要；没生成则为空串 */
        public final String summary;

        public Outcome(List<AiMessage> messages, int droppedMessages, String summary) {
            this.messages = messages;
            this.tokens = TokenEstimator.ofAll(messages);
            this.droppedMessages = droppedMessages;
            this.summary = summary == null ? "" : summary;
        }
    }

    /** 一次裁剪的得分 */
    public static final class Metrics {
        public final int probes;
        public final int survived;
        public final double weightedSurvival;
        /** 只统计 fact + pref：丢了会让人格崩、会踩雷的那一类 */
        public final double criticalSurvival;
        public final int tokens;
        public final int droppedMessages;

        Metrics(int probes, int survived, double weightedSurvival, double criticalSurvival,
                int tokens, int droppedMessages) {
            this.probes = probes;
            this.survived = survived;
            this.weightedSurvival = weightedSurvival;
            this.criticalSurvival = criticalSurvival;
            this.tokens = tokens;
            this.droppedMessages = droppedMessages;
        }
    }

    /** 一个裁剪策略 */
    public interface Strategy {
        String name();

        Outcome trim(CaseData c, String systemPrompt, int budgetTokens);
    }

    private ContextRetentionBench() {
    }

    // ========================= 数据集 =========================

    private static JSONObject cachedSet;

    private static synchronized JSONObject dataSet() {
        if (cachedSet != null) {
            return cachedSet;
        }
        try (InputStream in = ContextRetentionBench.class.getResourceAsStream("/eval/context-retention-set.json")) {
            if (in == null) {
                throw new IllegalStateException("找不到 /eval/context-retention-set.json");
            }
            String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            cachedSet = JSON.parseObject(text);
            return cachedSet;
        } catch (IOException e) {
            throw new IllegalStateException("读取基准数据集失败", e);
        }
    }

    public static String systemPrompt() {
        return dataSet().getString("systemPrompt");
    }

    public static List<CaseData> cases() {
        JSONArray arr = dataSet().getJSONArray("cases");
        List<CaseData> out = new ArrayList<>();
        for (int i = 0; i < arr.size(); i++) {
            JSONObject o = arr.getJSONObject(i);
            List<AiMessage> turns = new ArrayList<>();
            for (Object t : o.getJSONArray("turns")) {
                JSONObject m = (JSONObject) t;
                turns.add(new AiMessage(m.getString("role"), m.getString("content")));
            }
            List<Probe> probes = new ArrayList<>();
            for (Object p : o.getJSONArray("probes")) {
                JSONObject pp = (JSONObject) p;
                probes.add(new Probe(pp.getString("text"), pp.getString("kind"),
                        pp.getIntValue("weight"), pp.getString("note")));
            }
            out.add(new CaseData(o.getString("id"), o.getString("desc"), turns, probes));
        }
        return out;
    }

    // ========================= 指标 =========================

    /**
     * 打分。存活判定是「探针串是否还在最终 messages 的任意一条里」——
     * 包括摘要消息，因为摘要也是模型能看到的内容。
     */
    public static Metrics measure(CaseData c, Outcome o) {
        StringBuilder all = new StringBuilder();
        for (AiMessage m : o.messages) {
            all.append(m.getContent() == null ? "" : m.getContent()).append('\n');
        }
        String haystack = all.toString();

        int survived = 0;
        int totalWeight = 0;
        int survivedWeight = 0;
        int criticalWeight = 0;
        int criticalSurvived = 0;

        for (Probe p : c.probes) {
            boolean alive = haystack.contains(p.text);
            if (alive) {
                survived++;
            }
            totalWeight += p.weight;
            if (alive) {
                survivedWeight += p.weight;
            }
            if ("fact".equals(p.kind) || "pref".equals(p.kind)) {
                criticalWeight += p.weight;
                if (alive) {
                    criticalSurvived += p.weight;
                }
            }
        }
        double weighted = totalWeight == 0 ? 1.0 : (double) survivedWeight / totalWeight;
        double critical = criticalWeight == 0 ? 1.0 : (double) criticalSurvived / criticalWeight;
        return new Metrics(c.probes.size(), survived, weighted, critical, o.tokens, o.droppedMessages);
    }

    /**
     * 机械摘要：模拟「把要丢的轮次压成一段」的效果。
     *
     * <p>取每条用户消息的前 {@value #SUMMARY_HEAD} 个字拼起来，总长截到 {@value #SUMMARY_MAX}。
     * 为什么要截前 N 字而不是全文：真实模型压缩会保留主干、丢掉细节，
     * 这个做法同样会丢掉句子后半段的信息。所以它比"无损摘要"更接近实际，
     * 但仍然比真实模型宽松——真实模型会连同义改写都做掉。
     */
    static final int SUMMARY_HEAD = 26;
    static final int SUMMARY_MAX = 200;

    static String mechanicalSummary(List<AiMessage> dropped) {
        StringBuilder sb = new StringBuilder();
        for (AiMessage m : dropped) {
            if (!"user".equals(m.getRole())) {
                continue;
            }
            String s = m.getContent() == null ? "" : m.getContent().replace('\n', ' ');
            if (s.length() > SUMMARY_HEAD) {
                s = s.substring(0, SUMMARY_HEAD);
            }
            if (sb.length() > 0) {
                sb.append(" / ");
            }
            sb.append(s);
        }
        if (sb.length() > SUMMARY_MAX) {
            return sb.substring(0, SUMMARY_MAX) + "…";
        }
        return sb.toString();
    }

    /**
     * 判断一条消息是否在交代长期事实。
     *
     * <p>直接转发到生产实现 {@link ContextSignal}。基准必须测<b>真实的判定逻辑</b>，
     * 不能自己留一份"评测专用"的副本——那种副本一旦和线上漂移，
     * 基准就会持续通过而线上持续错，是最难发现的一类问题。
     */
    public static boolean carriesLongTermFact(AiMessage m) {
        return ContextSignal.carriesLongTermFact(m);
    }

    // ========================= 策略实现 =========================

    /**
     * S0：改造前的行为——按条数硬截，最多保留最近 5 轮。
     *
     * <p>摘要按空处理。真实实现里摘要有内容，但它压的是"还留着的最近 3 轮"，
     * 与保留下来的历史重复，不提供额外信息（这一点由 {@code DiaryChatMemory} 的
     * 淘汰与压缩顺序决定，见 {@code docs/上下文裁剪实验.md}）。
     */
    public static final class TailTruncate implements Strategy {
        private static final int KEEP_TURNS = 5;

        @Override
        public String name() {
            return "S0 尾部硬截 5 轮（改造前）";
        }

        @Override
        public Outcome trim(CaseData c, String systemPrompt, int budgetTokens) {
            List<AiMessage> out = new ArrayList<>();
            out.add(new AiMessage("system", systemPrompt));
            int from = Math.max(0, c.turns.size() - KEEP_TURNS * 2);
            int dropped = from;
            for (int i = from; i < c.turns.size(); i++) {
                out.add(c.turns.get(i));
            }
            out.add(new AiMessage("user", "（当前：她在写今天的日记）"));
            return new Outcome(out, dropped, "");
        }
    }

    /**
     * S1：改造前的线上行为——{@link PromptBudget} 从最旧的一对开始成对丢。
     *
     * <p>这里显式传 {@code uShapedPosition=false}。{@link PromptBudget} 现在默认是 U 型位置分
     * （开场保护），传默认值就测的是改造后，测不出"改造前"这个基线。
     *
     * <p>摘要块放在索引 1，而丢弃从索引 0 之后开始，所以<b>摘要第一个被丢</b>。
     */
    public static final class DropOldest implements Strategy {
        private final int summaryChars;

        public DropOldest(int summaryChars) {
            this.summaryChars = summaryChars;
        }

        @Override
        public String name() {
            return "S1 当前 PromptBudget（丢最旧）";
        }

        @Override
        public Outcome trim(CaseData c, String systemPrompt, int budgetTokens) {
            List<AiMessage> msg = new ArrayList<>();
            msg.add(new AiMessage("system", systemPrompt));
            String summary = "";
            if (summaryChars > 0) {
                // 模拟真实摘要：内容覆盖早期轮次，长度接近线上 300 字的上限
                summary = mechanicalSummary(c.turns.subList(0, Math.min(4, c.turns.size())));
                if (summary.length() > summaryChars) {
                    summary = summary.substring(0, summaryChars);
                }
                msg.add(new AiMessage("system", "以下是之前对话的简要摘要：\n" + summary));
            }
            msg.addAll(c.turns);
            msg.add(new AiMessage("user", "（当前：她在写今天的日记）"));

            PromptBudget.Result r = PromptBudget.fit(msg, budgetTokens, 1, false);
            return new Outcome(new ArrayList<>(r.messages()), r.droppedMessages(), "");
        }
    }

    /**
     * S2：分层保护 + 长期事实信号 + 淘汰前先压缩 + U 型位置分。四个开关，用于消融。
     *
     * <p>做成可关闭的，是为了回答一个必须回答的问题：<b>到底哪个组件在起作用？</b>
     * 如果只报"总分从 23% 到 75%"，那是把三件事混在一起说，被追问一句
     * "是哪一步带来的"就答不上来。
     *
     * <p>四条规则各自的针对性：
     * <ol>
     *   <li><b>摘要受保护</b>：它信息密度最高，不能排在"最旧"的位置等死。</li>
     *   <li><b>含长期事实的消息不按新旧丢</b>：20 轮前的一句"我怕冷"，价值高于 3 轮前的一句"嗯"。</li>
     *   <li><b>被丢的内容先压缩再走</b>：不压缩等于永久遗忘，压缩后至少留个引子。</li>
     *   <li><b>开场区按"最新"算分</b>：位置分的隐含假设"越新越重要"在第一条上失效——
     *       开场正是用户交代身份和处境的地方。这一条单独把关键事实保留率从 89.6% 抬到 100%。</li>
     * </ol>
     */
    public static final class Layered implements Strategy {

        private static final String NOTICE =
                "【上文已节选】更早的对话因为长度限制没有全部放进这次上下文。"
                        + "你看不到那部分，不要假设自己记得；对方提到你没见过的事就直接问，不要编。";
        /** 摘要最多占可用空间的这个比例。它压缩比高，但也不能挤掉全部原文 */
        private static final double SUMMARY_SHARE = 0.35;

        private final boolean useSignal;
        private final boolean useSummary;
        private final boolean useOpening;
        private final String label;

        /** 全量版本 */
        public Layered() {
            this(true, true, true, "S2 分层+信号+压缩+U型位置分");
        }

        public Layered(boolean useSignal, boolean useSummary, String label) {
            this(useSignal, useSummary, true, label);
        }

        public Layered(boolean useSignal, boolean useSummary, boolean useOpening, String label) {
            this.useSignal = useSignal;
            this.useSummary = useSummary;
            this.useOpening = useOpening;
            this.label = label;
        }

        @Override
        public String name() {
            return label;
        }

        @Override
        public Outcome trim(CaseData c, String systemPrompt, int budgetTokens) {
            AiMessage head = new AiMessage("system", systemPrompt);
            AiMessage tail = new AiMessage("user", "（当前：她在写今天的日记）");
            int n = c.turns.size();

            int room = budgetTokens - TokenEstimator.ofAll(List.of(head, tail));
            if (room <= 0) {
                // 连人设和当前消息都放不下：没有可裁的余地，如实返回首尾
                return new Outcome(new ArrayList<>(List.of(head, tail)), n, "");
            }
            // 摘要和节选提示都要从这里扣。第一版把摘要预留写成 SUMMARY_MAX/3，
            // 实际生成 200 字，结果裁完超预算 190 token——预留必须按真实上限算。
            int noticeCost = TokenEstimator.of("system") + TokenEstimator.of(NOTICE);
            int summaryBudget = useSummary ? (int) (room * SUMMARY_SHARE) : 0;
            int keepBudget = room - summaryBudget - noticeCost;

            // 第一步：给每条历史消息打分。高分 = 更该留。
            // 只用通用信号 + 位置衰减，看不到探针。
            // 位置分不是单调递增：开场区（第一条 user 和它的回复）按"最新"计。
            // 依据见 docs/上下文裁剪实验.md 的"U 型位置分"一节——用户在第一句里
            // 交代的是身份和处境，把它当成"最旧因此最该丢"是纯亏。
            int firstUser = -1;
            for (int i = 0; i < n; i++) {
                if ("user".equals(c.turns.get(i).getRole())) {
                    firstUser = i;
                    break;
                }
            }
            int openingEnd = firstUser + 1;
            Map<Integer, Integer> score = new LinkedHashMap<>();
            List<Integer> order = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int base = useOpening && i <= openingEnd ? n * 2 : i * 2;
                int bonus = useSignal && carriesLongTermFact(c.turns.get(i)) ? 100 : 0;
                score.put(i, base + bonus);
                order.add(i);
            }
            order.sort(Comparator.comparingInt(score::get));

            // 第二步：从高分往低分装，装不下的丢
            List<Integer> keptIdx = new ArrayList<>();
            int used = 0;
            for (int k = order.size() - 1; k >= 0; k--) {
                int idx = order.get(k);
                int cost = TokenEstimator.ofAll(List.of(c.turns.get(idx)));
                if (used + cost <= keepBudget) {
                    used += cost;
                    keptIdx.add(idx);
                }
            }
            keptIdx.sort(Integer::compareTo);

            // 第三步：被丢的先压缩再走。压缩不是免费的，只在确实有丢失时做
            List<AiMessage> dropped = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if (!keptIdx.contains(i)) {
                    dropped.add(c.turns.get(i));
                }
            }
            String summary = "";
            if (useSummary && !dropped.isEmpty()) {
                summary = mechanicalSummary(dropped);
                if (summary.length() > summaryBudget) {
                    summary = summary.substring(0, Math.max(0, summaryBudget)) + "…";
                }
            }

            List<AiMessage> out = new ArrayList<>();
            out.add(head);
            if (!summary.isEmpty()) {
                out.add(new AiMessage("system", "以下是之前对话的简要摘要：\n" + summary));
            }
            if (!keptIdx.isEmpty() && keptIdx.get(0) > 0) {
                out.add(new AiMessage("system", NOTICE));
            }
            for (int idx : keptIdx) {
                out.add(c.turns.get(idx));
            }
            out.add(tail);

            // 兜底：估算和实际总会有偏差，超了就从保留列表里低分的往下砍
            int guard = 0;
            while (TokenEstimator.ofAll(out) > budgetTokens && !keptIdx.isEmpty() && guard < n * 2) {
                int victim = 0;
                for (int j = 1; j < keptIdx.size(); j++) {
                    if (score.get(keptIdx.get(j)) < score.get(keptIdx.get(victim))) {
                        victim = j;
                    }
                }
                int removed = keptIdx.remove(victim);
                out.removeIf(m -> m.getContent().equals(c.turns.get(removed).getContent()));
                dropped.add(c.turns.get(removed));
                guard++;
            }

            return new Outcome(out, dropped.size(), summary);
        }
    }
}
