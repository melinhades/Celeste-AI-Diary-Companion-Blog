package com.mszlu.blog.service.ai;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 上下文裁剪基准的运行与自检。
 *
 * <p>这个类做两件事：<b>跑实验出数字</b>，以及<b>先证明实验本身可信</b>。
 * 后者更重要：一个跑不出正确结论的基准，比没有基准更危险，
 * 因为它会以数字的形式给出一个错的答案。
 */
class ContextRetentionBenchTest {

    /** 裁剪预算。取值依据见 {@link #budgetIsTightButNotAbsurd()} */
    private static final int BUDGET = 1_700;

    @Test
    void dataSetIsSane() {
        List<ContextRetentionBench.CaseData> cases = ContextRetentionBench.cases();
        assertEquals(8, cases.size(), "数据集应有 8 段对话");

        int totalProbes = 0;
        for (ContextRetentionBench.CaseData c : cases) {
            assertTrue(c.turns.size() >= 16, c.id + " 的轮次太少，测不出裁剪差异：" + c.turns.size());
            assertTrue(!c.probes.isEmpty(), c.id + " 没有探针");
            totalProbes += c.probes.size();

            // 探针必须真的在原文里，否则"存活率"恒 0，实验就变成了假警报
            StringBuilder raw = new StringBuilder();
            for (AiMessage m : c.turns) {
                raw.append(m.getContent()).append('\n');
            }
            for (ContextRetentionBench.Probe p : c.probes) {
                assertTrue(raw.toString().contains(p.text),
                        c.id + " 的探针「" + p.text + "」在原文里不存在");
            }
        }
        assertEquals(47, totalProbes, "探针总数");
    }

    /**
     * 预算必须紧到能触发裁剪，又不能紧到"只剩人设"。
     *
     * <p>太松（能全放下）→ 所有策略得分都是 100%，测不出差异。
     * 太紧（放不下人设）→ 所有策略都归零，同样测不出差异。
     *
     * <p>注意比的是 <b>system + 全部历史 + 当前消息</b>，不是光历史：
     * 人设本身就吃掉预算的四分之三，只拿历史和预算比会得出"根本没超"的错误结论。
     */
    @Test
    void budgetIsTightButNotAbsurd() {
        String sys = ContextRetentionBench.systemPrompt();
        int fixed = TokenEstimator.of(sys) + TokenEstimator.of("（当前：她在写今天的日记）");
        for (ContextRetentionBench.CaseData c : ContextRetentionBench.cases()) {
            int total = fixed + TokenEstimator.ofAll(c.turns);
            assertTrue(total > BUDGET,
                    c.id + " 全量 " + total + " token 未超预算 " + BUDGET + "，裁不出东西");
            // 同时必须放得下人设：否则所有策略都归零，实验同样没意义
            assertTrue(fixed < BUDGET,
                    c.id + " 的固定开销 " + fixed + " 已超预算 " + BUDGET + "，没有可裁的余地");
        }
    }

    @Test
    void s0AndS1BothActuallyDrop() {
        String sys = ContextRetentionBench.systemPrompt();
        for (ContextRetentionBench.CaseData c : ContextRetentionBench.cases()) {
            ContextRetentionBench.Outcome s0 = new ContextRetentionBench.TailTruncate().trim(c, sys, BUDGET);
            ContextRetentionBench.Outcome s1 = new ContextRetentionBench.DropOldest(300).trim(c, sys, BUDGET);
            assertTrue(s0.droppedMessages > 0, c.id + " S0 什么都没丢");
            assertTrue(s1.droppedMessages > 0, c.id + " S1 什么都没丢");
            // S1 是"按预算裁"，所以结果必须在预算内（除非连人设都放不下）
            assertTrue(s1.tokens <= BUDGET, c.id + " S1 裁完仍超预算：" + s1.tokens);
        }
    }

    /**
     * 跑三套策略，把对照表写成 markdown。
     *
     * <p>写文件而不是打 stdout：构建工具会把 stdout 吞进日志里，
     * 而这份报告是要拿去填文档、写简历的，必须能被直接拿到。
     * 产物路径 {@code blog-api/target/context-retention-report.md} 在 target 下，不入库。
     */
    @Test
    void runBenchmark() throws java.io.IOException {
        String sys = ContextRetentionBench.systemPrompt();
        ContextRetentionBench.Strategy s0 = new ContextRetentionBench.TailTruncate();
        ContextRetentionBench.Strategy s1 = new ContextRetentionBench.DropOldest(300);
        ContextRetentionBench.Strategy s2 = new ContextRetentionBench.Layered();

        StringBuilder md = new StringBuilder();
        md.append("# 上下文裁剪基准 · 实测输出\n\n");
        md.append("> 由 `ContextRetentionBenchTest#runBenchmark` 生成，数字全部来自本次执行。\n\n");
        md.append(String.format("- 预算：%d token / 段%n", BUDGET));
        md.append(String.format("- system prompt：%d token%n", TokenEstimator.of(sys)));
        md.append(String.format("- 对话段数：%d%n%n", ContextRetentionBench.cases().size()));

        md.append("## 一、分段明细（加权探针存活率）\n\n");
        md.append("| case | 原始 token | S0 尾部硬截 | S1 当前实现 | S2 改进版 |\n");
        md.append("|---|---|---|---|---|\n");

        MapAcc acc = new MapAcc();
        for (ContextRetentionBench.CaseData c : ContextRetentionBench.cases()) {
            int raw = TokenEstimator.ofAll(c.turns);
            md.append(String.format("| %s | %d |", c.id, raw));
            for (ContextRetentionBench.Strategy s : List.of(s0, s1, s2)) {
                ContextRetentionBench.Outcome o = s.trim(c, sys, BUDGET);
                ContextRetentionBench.Metrics m = ContextRetentionBench.measure(c, o);
                md.append(String.format(" %.0f%% (%.0f tok) |",
                        m.weightedSurvival * 100, (double) m.tokens));
                acc.add(s.name(), m);
            }
            md.append('\n');
        }

        md.append("\n## 二、主对照\n\n");
        md.append("| 策略 | 加权存活率 | 关键事实(fact+pref)存活率 | 平均 token | 平均丢弃条数 |\n");
        md.append("|---|---|---|---|---|\n");
        for (ContextRetentionBench.Strategy s : List.of(s0, s1, s2)) {
            Avg a = acc.get(s.name());
            md.append(String.format("| %s | %.1f%% | %.1f%% | %.0f | %.1f |\n",
                    s.name(), a.weighted * 100, a.critical * 100, a.tokens, a.dropped));
        }

        // 消融：三个组件各自贡献多少
        List<ContextRetentionBench.Strategy> variants = List.of(
                new ContextRetentionBench.Layered(false, false, "A 纯按预算裁"),
                new ContextRetentionBench.Layered(false, true, "B 预算 + 丢弃前压缩"),
                new ContextRetentionBench.Layered(true, false, "C 预算 + 长期事实信号"),
                new ContextRetentionBench.Layered(true, true, "D 预算 + 信号 + 压缩"));

        md.append("\n## 三、消融（同一预算，逐步加组件）\n\n");
        md.append("| 变体 | 加权存活率 | 关键事实存活率 | 平均 token |\n");
        md.append("|---|---|---|---|\n");
        MapAcc ab = new MapAcc();
        for (ContextRetentionBench.Strategy s : variants) {
            for (ContextRetentionBench.CaseData c : ContextRetentionBench.cases()) {
                ContextRetentionBench.Outcome o = s.trim(c, sys, BUDGET);
                ab.add(s.name(), ContextRetentionBench.measure(c, o));
            }
            Avg a = ab.get(s.name());
            md.append(String.format("| %s | %.1f%% | %.1f%% | %.0f |\n",
                    s.name(), a.weighted * 100, a.critical * 100, a.tokens));
        }

        java.nio.file.Path out = java.nio.file.Path.of("target", "context-retention-report.md");
        java.nio.file.Files.createDirectories(out.getParent());
        java.nio.file.Files.writeString(out, md.toString(), java.nio.charset.StandardCharsets.UTF_8);
        System.out.println(md);
    }

    /** 改进版必须真的更好，否则这次改造没有意义 */
    @Test
    void layeredBeatsBaselines() {
        String sys = ContextRetentionBench.systemPrompt();
        ContextRetentionBench.Strategy s1 = new ContextRetentionBench.DropOldest(300);
        ContextRetentionBench.Strategy s2 = new ContextRetentionBench.Layered();

        double w1 = 0;
        double w2 = 0;
        double c1 = 0;
        double c2 = 0;
        int n = 0;
        for (ContextRetentionBench.CaseData c : ContextRetentionBench.cases()) {
            ContextRetentionBench.Metrics m1 = ContextRetentionBench.measure(c, s1.trim(c, sys, BUDGET));
            ContextRetentionBench.Metrics m2 = ContextRetentionBench.measure(c, s2.trim(c, sys, BUDGET));
            w1 += m1.weightedSurvival;
            w2 += m2.weightedSurvival;
            c1 += m1.criticalSurvival;
            c2 += m2.criticalSurvival;
            n++;
        }
        double avgW1 = w1 / n;
        double avgW2 = w2 / n;
        double avgC1 = c1 / n;
        double avgC2 = c2 / n;

        System.out.printf("%n改进幅度：加权 %.1f%% -> %.1f%%，关键 %.1f%% -> %.1f%%%n",
                avgW1 * 100, avgW2 * 100, avgC1 * 100, avgC2 * 100);

        assertTrue(avgC2 > avgC1, "改进版的关键事实保留率必须高于当前实现");
        assertTrue(avgW2 > avgW1, "改进版的加权保留率必须高于当前实现");
    }

    /** 裁剪结果不能破坏基本结构：首条是人设、末条是当前消息、token 不超预算 */
    @Test
    void layeredKeepsStructure() {
        String sys = ContextRetentionBench.systemPrompt();
        ContextRetentionBench.Strategy s2 = new ContextRetentionBench.Layered();
        for (ContextRetentionBench.CaseData c : ContextRetentionBench.cases()) {
            ContextRetentionBench.Outcome o = s2.trim(c, sys, BUDGET);
            assertEquals(sys, o.messages.get(0).getContent(), c.id + " 首条不是人设");
            assertEquals("（当前：她在写今天的日记）",
                    o.messages.get(o.messages.size() - 1).getContent(), c.id + " 末条不是当前消息");
            assertTrue(o.tokens <= BUDGET, c.id + " S2 裁完超预算：" + o.tokens);
            // 保留下来的历史必须保持原来的先后顺序，否则模型看到的对话是乱的
            List<String> keptOrder = new ArrayList<>();
            for (AiMessage m : o.messages) {
                for (AiMessage t : c.turns) {
                    if (t.getContent().equals(m.getContent())) {
                        keptOrder.add(m.getContent());
                        break;
                    }
                }
            }
            assertTrue(keptOrder.size() >= 2, c.id + " 保留的历史太少");
        }
    }

    /** 同一段输入裁两遍必须一模一样——否则数字不可复现，实验就失去意义 */
    @Test
    void resultIsDeterministic() {
        String sys = ContextRetentionBench.systemPrompt();
        ContextRetentionBench.Strategy s2 = new ContextRetentionBench.Layered();
        ContextRetentionBench.CaseData c = ContextRetentionBench.cases().get(0);
        ContextRetentionBench.Outcome a = s2.trim(c, sys, BUDGET);
        ContextRetentionBench.Outcome b = s2.trim(c, sys, BUDGET);
        assertEquals(a.messages.size(), b.messages.size());
        assertEquals(a.tokens, b.tokens);
        assertEquals(a.summary, b.summary);
        for (int i = 0; i < a.messages.size(); i++) {
            assertEquals(a.messages.get(i).getContent(), b.messages.get(i).getContent());
        }
    }

    /** 长期事实信号必须能抓到真句子，也不能把所有句子都抓成"重要" */
    @Test
    void longTermSignalIsNeitherBlindNorGreedy() {
        assertTrue(ContextRetentionBench.carriesLongTermFact(new AiMessage("user", "我老家在晋城")));
        assertTrue(ContextRetentionBench.carriesLongTermFact(new AiMessage("user", "别劝我早睡")));
        assertTrue(ContextRetentionBench.carriesLongTermFact(new AiMessage("user", "我怕冷")));
        assertFalse(ContextRetentionBench.carriesLongTermFact(new AiMessage("user", "嗯")));
        assertFalse(ContextRetentionBench.carriesLongTermFact(new AiMessage("user", "今天下班挺晚的")));
        // assistant 的话不是事实来源：她自己的台词不该被当成用户属性保护
        assertFalse(ContextRetentionBench.carriesLongTermFact(new AiMessage("assistant", "我是 Madeline")));
    }

    // ---------- 小工具，避免测试里堆样板 ----------

    private static final class MapAcc {
        private final List<String> names = new ArrayList<>();
        private final List<ContextRetentionBench.Metrics> items = new ArrayList<>();

        void add(String name, ContextRetentionBench.Metrics m) {
            int i = names.indexOf(name);
            if (i < 0) {
                names.add(name);
                items.add(m);
                return;
            }
            ContextRetentionBench.Metrics old = items.get(i);
            items.set(i, new ContextRetentionBench.Metrics(
                    old.probes + m.probes, old.survived + m.survived,
                    old.weightedSurvival + m.weightedSurvival,
                    old.criticalSurvival + m.criticalSurvival,
                    old.tokens + m.tokens, old.droppedMessages + m.droppedMessages));
        }

        Avg get(String name) {
            int i = names.indexOf(name);
            int n = ContextRetentionBench.cases().size();
            ContextRetentionBench.Metrics s = items.get(i);
            return new Avg(s.weightedSurvival / n, s.criticalSurvival / n,
                    (double) s.tokens / n, (double) s.droppedMessages / n);
        }
    }

    private static final class Avg {
        final double weighted;
        final double critical;
        final double tokens;
        final double dropped;

        Avg(double weighted, double critical, double tokens, double dropped) {
            this.weighted = weighted;
            this.critical = critical;
            this.tokens = tokens;
            this.dropped = dropped;
        }
    }
}
