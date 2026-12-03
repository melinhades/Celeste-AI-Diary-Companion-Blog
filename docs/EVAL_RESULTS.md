# 评测结果（离线可复现）

> 最后更新：2026-12-03。
> 这一页只放**离线、可复现、不调外部 AI** 的数字。线上延迟、真实上游 TTFT、
> LLM-as-Judge 双盲 Δ 都还没有数字，缺口在文末明确列出，不拿本机结果冒充。

## 怎么复现

```bash
# 全部离线评测（默认构建就会跑）
mvn -pl blog-api -am test

# 只看汇总
mvn -pl blog-api -Dtest=EvalSummaryTest -Dsurefire.failIfNoSpecifiedTests=false test
cat blog-api/target/eval-summary.md

# 分段明细 / 四策略对照 / 消融表
cat blog-api/target/context-retention-report.md

# RAG 召回 5 场景（默认跳过）
mvn -pl blog-api test -Deval=true
```

## 一、上下文裁剪（`ContextRetentionBench`）

口径：8 段多轮对话、47 个探针，预算 1700 token / 段；
「存活」= 探针文本仍在喂给模型的上下文里。

| 指标 | 当前实现（S3：分层 + 信号 + 压缩 + U 型位置分） | 改造前（S0：尾部硬截 5 轮） | 闸门 |
|---|---|---|---|
| 加权探针存活率 | **91.5%** | 22.8% | ≥ 88% |
| 关键事实（fact + pref）存活率 | **100.0%** | 10.4% | ≥ 99% |
| 裁剪后平均 token | 1658 | 1528 | ≤ 1700 |

四套策略的主对照与逐段明细：

| 策略 | 加权存活率 | 关键事实存活率 | 平均 token |
|---|---|---|---|
| S0 尾部硬截 5 轮（改造前） | 22.8% | 10.4% | 1528 |
| S1 丢最旧 | 62.3% | 64.6% | 1665 |
| S2 分层 + 信号 + 压缩（线性位置分） | 84.5% | 89.6% | 1680 |
| **S3 分层 + 信号 + 压缩 + U 型位置分（当前）** | **91.5%** | **100.0%** | 1658 |

消融（同一预算，逐步加组件）：纯预算裁 + U 型 32.8% / 20.8%；
加「丢弃前压缩」70.7% / 91.7%；加「长期事实信号」68.6% / 75.0%；
全量 91.5% / 100.0%；全量但关掉 U 型位置分 84.5% / 89.6%。
另有 6 档预算（1450–2600）的稳健性断言，确认 U 型位置分不是单点调参。

## 二、评测集与守卫

| 项目 | 值 | 说明 |
|---|---|---|
| Agent 评测用例 | 12 | `src/test/resources/eval/agent-eval-set.json` |
| 覆盖分支 | 5 | 每条用例必须真的命中它声称的分支，否则构建红 |
| 上下文数据集 | 8 段 / 47 探针 | 探针必须真的存在于原文，否则「存活率恒 0」会是假警报 |
| `mvn clean verify` | 403 通过 / 23 跳过 | Checkstyle 0、SpotBugs 0（2026-12-03 实测） |

已知缺口（故意保留成会失败的断言，修好后改成正常用例）：
安全前置正则漏了「撑不下去」「想消失」这类口语化危机表达，见
`AgentEvalSetTest#knownGap_colloquialCrisisPhrasingBypassesLocalPrefilter`。

## 三、延迟相关（本机，不是线上）

| 指标 | 值 | 来源 |
|---|---|---|
| 重复 embedding 查询 | 2 次 → **1 次** | `AiLatencyFourPagesTest` |
| 模拟上游 250ms：首调 / 缓存命中 | 376ms / **0ms** | 同上，本机 HttpServer |

其余四页提速（分档预算、SSE 早启、流式主持、旁路线程池隔离）见
`.trae/specs/ai-latency-four-pages.md`，其中明确标注「需部署后实测」。

## 四、还没有的数字（别拿上面的填）

- **线上 P95 / QPS / 错误率**：没有 wrk / k6 / JMeter 压测。
- **真实上游 TTFT / 总耗时 / 降级次数**：主模型基线时就在排队（智谱 1305），
  本机上游测不出真实链路。
- **Recall@5**：`RAGEvalTest` 是 5 个场景的通过/失败断言，不是可比较的分数。
- **LLM-as-Judge 双盲 Δ**：`LlmJudgeBlindEvalTest` 目前是协议骨架，
  用 `-Deval.judge=true` 开启会显式抛 `UnsupportedOperationException`，
  刻意不做成永远绿色的假测试。接线步骤写在那个类的 Javadoc 里。

## 五、口径约定

改提示词、改裁剪策略、改打分公式后，先跑 `mvn test` 看闸门是否变红，
再把本节数字与 `target/eval-summary.md` 一起更新。
**任何线上数字都必须单独标注环境、样本量与时间窗口**，不能与本机离线数字混在一张表里。
