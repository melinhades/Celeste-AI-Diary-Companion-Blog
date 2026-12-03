package com.mszlu.blog.service.ai;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 一页式评测汇总：把「离线、可复现、不花钱」的指标集中跑一遍并写成 markdown。
 *
 * <p>为什么单独有这个类：原先数字散在 {@code ContextRetentionBenchTest} 的 stdout、
 * {@code target/context-retention-report.md}、以及若干守卫测试里。改一次提示词，
 * 没人知道该看哪份、也不知道阈值是多少。这里把「当前值 + 不许退化的下限」钉在一起，
 * 产物落在 {@code target/eval-summary.md}，可直接贴进 README / 面试材料。</p>
 *
 * <p>明确不做的事：LLM-as-Judge 双盲需要真实上游、会花钱且结果有随机性，
 * 因此放在 {@link LlmJudgeBlindEvalTest} 里用 {@code -Deval.judge=true} 显式开启，
 * 默认构建绝不触碰外部 API。</p>
 */
class EvalSummaryTest {

    private static final int BUDGET = 1_700;

    /** 当前实现（S3）的加权存活率下限：低于它就是上下文裁剪退化，必须拦在合入前 */
    private static final double MIN_WEIGHTED = 0.88;
    /** 关键事实（fact + pref）必须全保住：这类信息丢了会直接表现为「她不记得你说过的话」 */
    private static final double MIN_CRITICAL = 0.99;

    @Test
    @DisplayName("汇总离线评测指标并生成 target/eval-summary.md")
    void writeSummary() throws IOException {
        String sys = ContextRetentionBench.systemPrompt();
        List<ContextRetentionBench.CaseData> cases = ContextRetentionBench.cases();

        double weighted = 0;
        double critical = 0;
        double baselineWeighted = 0;
        double baselineCritical = 0;
        double tokens = 0;
        for (ContextRetentionBench.CaseData c : cases) {
            ContextRetentionBench.Metrics current = ContextRetentionBench.measure(c,
                    new ContextRetentionBench.Layered().trim(c, sys, BUDGET));
            ContextRetentionBench.Metrics baseline = ContextRetentionBench.measure(c,
                    new ContextRetentionBench.TailTruncate().trim(c, sys, BUDGET));
            weighted += current.weightedSurvival;
            critical += current.criticalSurvival;
            baselineWeighted += baseline.weightedSurvival;
            baselineCritical += baseline.criticalSurvival;
            tokens += current.tokens;
        }
        int n = cases.size();
        double w = weighted / n;
        double c = critical / n;
        double bw = baselineWeighted / n;
        double bc = baselineCritical / n;

        int agentCases = 0;
        Set<String> branchNames = new HashSet<>();
        try (InputStream in = getClass().getResourceAsStream("/eval/agent-eval-set.json")) {
            if (in != null) {
                JSONObject root = JSON.parseObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                JSONArray arr = root.getJSONArray("cases");
                if (arr != null) {
                    agentCases = arr.size();
                    for (int i = 0; i < arr.size(); i++) {
                        JSONObject one = arr.getJSONObject(i);
                        branchNames.add(one.getString("branch"));
                    }
                }
            }
        }
        long branches = branchNames.size();

        StringBuilder md = new StringBuilder();
        md.append("# 评测汇总 · 离线可复现\n\n");
        md.append("> 由 `EvalSummaryTest#writeSummary` 生成。全部指标来自本地数据集与纯函数，\n");
        md.append("> 不调用任何外部 AI 服务，因此每次 `mvn test` 都能得到同一组数字。\n\n");
        md.append("| 指标 | 当前值 | 改造前基线 | 下限闸门 |\n");
        md.append("|---|---|---|---|\n");
        md.append(String.format("| 上下文加权存活率 | %.1f%% | %.1f%% | ≥ %.0f%% |%n",
                w * 100, bw * 100, MIN_WEIGHTED * 100));
        md.append(String.format("| 关键事实存活率 | %.1f%% | %.1f%% | ≥ %.0f%% |%n",
                c * 100, bc * 100, MIN_CRITICAL * 100));
        md.append(String.format("| 裁剪后平均 token | %.0f | — | ≤ 预算 %d |%n", tokens / n, BUDGET));
        md.append(String.format("| 上下文评测对话段数 | %d | — | ≥ 8 |%n", n));
        md.append(String.format("| Agent 评测用例 / 分支覆盖 | %d / %d | — | ≥ 12 / ≥ 5 |%n",
                agentCases, branches));
        md.append("\n## 口径与边界\n\n");
        md.append("- 上下文裁剪：8 段多轮对话、47 个探针，预算 1700 token；\n");
        md.append("  「存活」= 探针文本仍在喂给模型的上下文里，由 `ContextRetentionBench` 判定。\n");
        md.append("- 分段明细、四套策略对照与消融表见 `target/context-retention-report.md`。\n");
        md.append("- RAG 召回 5 场景（`RAGEvalTest`）默认跳过，用 `mvn test -Deval=true` 跑；\n");
        md.append("  它验证的是「该召回的有没有召回」，不是可比较的 Recall@5 分数。\n");
        md.append("- **LLM-as-Judge 双盲 Δ 未纳入本表**：需要真实上游、结果有随机性，\n");
        md.append("  用 `mvn test -Deval.judge=true -Dtest=LlmJudgeBlindEvalTest` 单独跑。\n");
        md.append("- 以上全部是离线/本机数字，**不是线上 P95、不是真实上游延迟**。\n");

        Path out = Path.of("target", "eval-summary.md");
        Files.createDirectories(out.getParent());
        Files.writeString(out, md.toString(), StandardCharsets.UTF_8);

        assertTrue(w >= MIN_WEIGHTED,
                "加权存活率退化到 " + w + "，低于闸门 " + MIN_WEIGHTED);
        assertTrue(c >= MIN_CRITICAL,
                "关键事实存活率退化到 " + c + "，低于闸门 " + MIN_CRITICAL);
        assertTrue(tokens / n <= BUDGET, "裁剪后平均 token 超出预算");
        assertTrue(agentCases >= 12 && branches >= 5, "Agent 评测集覆盖不足");
    }
}
