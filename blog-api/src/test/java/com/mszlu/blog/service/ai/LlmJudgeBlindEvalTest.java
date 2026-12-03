package com.mszlu.blog.service.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * LLM-as-Judge 双盲对照（需要真实上游，默认不执行）。
 *
 * <p>开启方式：{@code mvn -pl blog-api test -Deval.judge=true -Dtest=LlmJudgeBlindEvalTest}，
 * 并注入 {@code AI_API_KEY} / {@code AI_BASE_URL} / {@code AI_MODEL}（Judge 模型可用
 * {@code AI_JUDGE_MODEL} 单独指定，默认复用主模型但建议换更强的）。</p>
 *
 * <p>为什么默认关：这类评测要花 token、结果带随机性，放进日常构建会让 CI 变成
 * 「有时红有时绿」的噪声源，也会让没配 Key 的贡献者直接构建失败。它属于
 * 「改提示词前后各跑一次、人工看报告」的离线决策工具，不是回归门禁。</p>
 *
 * <p><b>当前状态：协议骨架，尚未接线到真实 Judge 客户端。</b>刻意不写一个永远返回 true
 * 的假测试——那会让 README 里「有 LLM 双盲评测」变成一句假话。接线前本类被
 * 系统属性门控跳过，README / EVAL_RESULTS.md 也明确标注 Δ 尚无数字。</p>
 */
@Tag("eval")
@EnabledIfSystemProperty(named = "eval.judge", matches = "true")
class LlmJudgeBlindEvalTest {

    @Test
    @DisplayName("双盲对照：A/B 两版提示词匿名打分，输出 Δ 与逐例明细")
    void blindComparison() {
        // 接线清单（按序实现，别跳步）：
        // 1. 从 src/test/resources/eval/ 读取成对用例（同一输入、两份候选输出）；
        // 2. 随机化 A/B 顺序并保存映射，Judge 看不到哪版是当前版本 —— 这是「双盲」的关键；
        // 3. 用 AiClient.chatQuick 调 Judge，要求只输出 {winner: A|B|tie, reason}；
        // 4. 还原映射，统计 win / lose / tie 与 Wilson 置信区间；
        // 5. 写 target/llm-judge-report.md，把 Δ 和逐例明细落盘（stdout 会被构建工具吞掉）。
        throw new UnsupportedOperationException(
                "LLM 双盲评测尚未接线：实现上面 5 步后再启用，不要用假通过掩盖缺口");
    }
}
