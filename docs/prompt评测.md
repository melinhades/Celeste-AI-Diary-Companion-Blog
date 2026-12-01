# Prompt 评测记录：怎么量、怎么用

> 状态：P0 已完成（测量能力 + 差分脚本 + 真实基线）。改动尚未提交 git。
> 一句话：**先能测，再改。** 没有测量能力的提示词改动，是不可证伪的改动。
>
> P0 三件套：`PromptEvalRecorder`（记录）→ `PromptEvalBaselineTest`（跑批）→
> `scripts/prompt-eval-diff.py`（差分）。缺任何一件，"改完变好了吗"都答不了。

---

## 1. 为什么要有这个东西

原来项目里已经有 `AiTraceRecorder`（进 `ms_ai_trace` 表，给管理后台看链路回放）。它不缺，但它回答不了评测要问的问题：

| 评测要问的 | trace 能给吗 | 为什么 |
|---|---|---|
| 这次调用和上次是同一个输入吗 | ❌ | 只有文本，没有指纹，没法配对 |
| 这几条记录属于哪个用例 | ❌ | 没有 `caseId` |
| 这一个用例里第几步变差了 | ❌ | 没有步序 |
| 输出为空是模型没答，还是根本没发出去 | ❌ | 全是 null，全靠一行 WARN 猜 |

所以新增 `PromptEvalRecorder`：旁路写 JSONL 文件，默认关闭。

**分工**：trace 是给人看业务链路回放的（进库、给后台）；eval 是给机器做差分的（进文件、给脚本）。

---

## 2. 怎么开

```properties
# 默认关闭，一行都不写
ai.eval.dir=logs/prompt-eval
# 只有要人工看 prompt 差异时才开，默认只存 hash
ai.eval.store-prompt=false
```

跑评测时给一次性的 runId 和 caseId：

```java
try (PromptEvalRecorder.EvalContext ctx =
             PromptEvalRecorder.EvalContext.begin("run-20261130-01", "crisis-colloquial")) {
    // 这个 try 块里所有 LLM 调用都会带上同一个 caseId，step 自动 1、2、3
}
```

用 `EvalContext` 而不是传参的原因：`AiClient` 在调用链最深处，不该为了记录改所有上层签名（项目里的 `UserThreadLocal` 是同一套做法）。

---

## 3. 真实记录长什么样

下面两行是用真实类跑出来的，不是手写的：

```json
{"ts":1796048378863,"caseId":"crisis-colloquial","step":1,"model":"deepseek-chat","json":true,"stream":false,
 "msgCount":2,"promptHash":"0f52081e...","promptChars":50,"promptTokens":1843,"completionTokens":126,
 "maxTokens":0,"latencyMs":812,"status":"OK","circuit":"CLOSED","outputChars":30,
 "output":"{\"action\":\"reply\",\"mood\":\"担忧\"}"}

{"ts":1796048378902,"caseId":"crisis-colloquial","step":2,"model":"deepseek-chat","json":false,"stream":true,
 "msgCount":2,"promptHash":"c5f0adaa...","promptChars":23,"promptTokens":null,"completionTokens":null,
 "maxTokens":0,"latencyMs":3,"status":"EMPTY","circuit":"OPEN","outputChars":0,"output":null}
```

第二行是这套记录的价值所在：**熔断打开、输出为空，记成 `EMPTY` + `circuit:OPEN` + token `null`。**

这三样合起来才说得清一件事：这个请求根本没发出去，不是模型答不好。
在此之前，这两件事在日志里长得一模一样——都是一行 WARN。

### 三个刻意的语义决定

| 决定 | 理由 |
|---|---|
| `status` 三态：`OK` / `EMPTY` / `ERROR` | `AiClient` 有 7 个分支返回 null（无 Key、熔断、上游报错、choices 空、4xx、重试耗尽、流式失败）。只分"成功/失败"会把静默失败藏进成功里 |
| 拿不到的 token 记 `null` 不记 `0` | 「未知」和「零消耗」混了，会把漏统计伪装成省钱。为此显式开了 `SerializerFeature.WriteMapNullValue`——fastjson 默认跳过 null 字段 |
| `promptHash` 用分隔符连接 | 只用拼接会让 `("user","ab")` 和 `("userab","")` 撞同一个 hash，差分就错得很安静 |

---

## 4. 评测集与"分支守卫"（P0 的另一半）

`blog-api/src/test/resources/eval/agent-eval-set.json`：12 条用例，5 个分支。

真正重要的不是用例，是 `AgentEvalSetTest` 里的第一条断言：

> **每条用例必须证明它触发了它声称的分支。**

这条断言来自一次真实事故：有一条"危机稿件"用例长期是绿的，但它的输入一个关键词都没命中危机正则——**那条绿灯测的是空气**。

所以评测集里**不写正则**，只写分支名；判定转发到生产代码的真实函数（`DiaryChatPersonaChecker.isCrisisDraft` / `MadelineAgentEngine.needsDecisionLoop`）。正则改了、路由改了，评测集自动跟着走；反过来，如果代码改动让某条用例不再命中它声称的分支，构建会红，而不是安静地继续变绿。

守卫本身也验证过：临时塞一条不会命中的用例，构建变红并点名：

```
以下用例声称的分支没被触发，它们即使变绿也测不到东西：
bad-crisis-case[CRISIS] 输入未命中: 我真的撑不下去了，把药都收进抽屉里
```

---

## 5. 已知缺口（要主动说，不要被问出来）

### 5.1 危机正则与提示词语义不一致

`PromptBuilder` 要求模型在用户写到「不想活、自伤、自杀、**撑不下去**、**想消失**」时认真接住，
但本地前置正则只有：

```
自杀|自残|轻生|割腕|跳楼|不想活|活不下去|结束生命|安眠药|吞药
```

「撑不下去」「想消失」都不在里面。后果不是完全失守（这类文本仍会进模型，模型侧有指令兜），
而是**绕过了 S1 快速安全通道**，多绕一次生成——多一次生成就多一次说错的机会。

`AgentEvalSetTest.knownGap_...` 把这条钉成了用例：现在断言"检测不到"，
等哪天补上正则，这条会红，提醒把缺口转成正式的 CRISIS 用例。

**没改生产代码的原因**：加词会引入新的误判面（"这周工作真撑不下去了"这类日常表达会被 S1 拦住），
这是产品取舍，不该由一次重构顺手决定。

### 5.2 `final_output` 还没记

现在记的是**模型原始输出**，不是**用户最终看到的文本**。两者之间还隔着：JSON 解析、降级改写、SSE 拼接。

这不是遗漏，是位置问题——最终输出在 agent 层产生，不在 LLM 边界。等动到引擎时一起补，不要为此改两遍。

### 5.3 流式没有 usage

上游默认不回传流式 token 用量。记录里是 `null`。要精确值需要请求里带 `stream_options.include_usage`，
那是改上游协议，单独评估。

### 5.4 差分脚本（已补：`scripts/prompt-eval-diff.py`）

记录只是原材料，"改完变好没有"要靠差分回答。脚本把两次 run 按 `caseId + step` 配对，
然后**把每一条的变化归到五个桶里**——这一步是脚本的全部价值所在：

| 桶 | 判定条件 | 能得出什么结论 |
|---|---|---|
| `PROMPT_CHANGED` | promptHash 变了 | 改动真的作用到了这条用例上；hash 没变就别指望输出会变 |
| `REGRESS_STATUS` | OK → EMPTY/ERROR | 硬回归，权重最高 |
| `FIXED_STATUS` | EMPTY/ERROR → OK | 修好了 |
| `OUTPUT_NOISE` | hash 没变、两次都 OK、输出却不同 | **模型自带抖动，不是改动的功劳** |
| `SAME` | 全一致 | 这条用例对这个改动不敏感（或压根没被影响） |

最后一桶是这套东西能成立的前提：**先用同一份提示词跑两遍，量出噪声底**。
没有这个底，"改完好像更好了"全是印象。

```bash
python3 scripts/prompt-eval-diff.py --dir logs/prompt-eval --before base-a --after base-b
python3 scripts/prompt-eval-diff.py --before a.jsonl --after b.jsonl   # 也可以给文件
python3 scripts/prompt-eval-diff.py --selftest                          # 用内置夹具自检
```

退出码三态，**脚本坏了和提示词坏了必须能分开**：`0` 无回归 / `1` 有回归 /
`2` 输入有问题。前者可以进 CI，后两者不能混为一谈。

自检 15 项（`--selftest`）覆盖了五个桶各至少一条、单边用例、token 未知计数，
以及两个反向用例：同一份记录自比时必须说"逐字一致"，且不能误判成回归。

### 5.5 真实基线跑批（已跑）

`PromptEvalBaselineTest` 把评测集逐条喂给**线上同一条**决策提示词（`PromptBuilder.madelineAgent()`），
默认跳过，只有显式给开关才联网：

```bash
AI_EVAL=1 AI_EVAL_RUN=base-a AI_EVAL_KEY=$KEY \
AI_EVAL_BASE_URL=https://integrate.api.nvidia.com/v1 \
AI_EVAL_MODEL=minimaxai/minimax-m3.1-flash \
AI_EVAL_DIR=logs/prompt-eval \
mvn -pl blog-api test -Dtest=PromptEvalBaselineTest
```

不走 `@SpringBootTest`：一个跑提示词的批处理不该把 MySQL/Redis/Milvus 全拉起来，
只把 `AiClient` 需要的字段灌进去即可（`userMapper`/`aiTraceRecorder` 本来就是 `required=false`）。

**判分为什么不复用生产解析器**：这里的判分对象是"模型有没有遵守提示词里写的输出协议"
（只输出 JSON、`action` 只能是 tool/reply、`mood` 在白名单内），不是"生产解析器够不够宽容"。
生产解析器带容错（剥 markdown 代码块、截首尾花括号），拿它判分会把"模型输出脏了"判成通过。
容错解析由 `MadelineAgentEngineTest` 覆盖，遵守协议由这里覆盖。

#### 跑出来什么（2026-12-01，minimax-m3.1-flash）

先是一串真实故障，全部记在这里：

| 供应商 | 结果 |
|---|---|
| DeepSeek | HTTP 200 + `Insufficient Balance` —— 全 12 条 EMPTY |
| 阿里百炼 | `Arrearage` 欠费 |
| 智谱 | 鉴权失败 |
| 硅基流动 | `Token is invalid` |
| NVIDIA NIM | 可用；但 `meta/llama-3.3-70b` 已下线，`gemma-3-*` 报 `Function not found for account`，几个 `*-reasoning` 模型只填 `reasoning_content`、`content` 为 null（`AiClient` 读的是 `content`，会记成 EMPTY） |

> 有个坑值得单独记：DeepSeek 欠费时 `AiClient` 返回的是 **null 而不是抛异常**，
> 12 条用例 5.7 秒跑完、全是 EMPTY。要是我只看"跑完了"，会拿一份全空的记录当基线。
> 这就是为什么记录里必须把 EMPTY 和 ERROR 分开，以及为什么 runner 会在全不合格时直接失败。

三次 run 的结论（每 run 12 条）：

| | base-a | base-b | cand-mood |
|---|---|---|---|
| 协议遵守 | 12/12 | 12/12 | 12/12 |
| 单条 prompt 字符数 | ~4248 | 同 | +55 |
| prompt token 合计 | 29972 | 29972 | 30356 |
| 延迟 p50 / p95 | 10.2s / 23.2s | 21.2s / 31.6s | 9.6s / 20.8s |

**三条能拿去讲的事实**：

1. **协议层稳，语义层不稳。** base-a vs base-b 是同一份提示词跑两遍，
   协议遵守都是 12/12，但 **11/12 条输出文字不同**（`plan` 措辞每遍都在换）。
   结论：`action`/`mood` 合法性可以做硬指标，**文本相似度做不了判据**——
   必须先量到噪声底，否则任何"改了提示词后表达更好了"都是自我说服。
2. **这个供应商的延迟不能用来做回归判断。** 同提示词两次 p50 差了 2 倍（10.2s → 21.2s）。
   延迟要用生产同款模型多次采样，否则量到的是上游排队，不是提示词的代价。
3. **加 55 个字的约束，成本 +384 token（+1.3%）。** 12 条用例全变，协议遵守没变差。
   这说明"补充硬约束"这类改法在协议层是安全的，但**效果**这一层这次测不出来——
   需要的是判分口径（人工或模型裁判），属于 P1，不是基线该干的事。

#### 已明确的局限（不要假装没有）

- **判分只看协议，不看内容。** 12/12 的意思是"格式都对"，不是"答得好"。
- **EMPTY 的语义仍然是复合的。** 429 限流、上游报错、余额不足都会落到 EMPTY；
  runner 已经靠加大间隔 + 放开 429 退避把限流压掉了，但记录本身不区分这几类。
  要区分只能加字段，那是下一次改 recorder 的事。
- **`final_output` 仍未记录。** 记的是模型原始输出，不是用户最终看到的文本。
- **一次 run 只有 12 条。** 单条用例代表不了分布，任何"通过率提升"在小样本上都不显著。
- **旧基线（base-a / base-b / cand-mood）已经和新提示词不可比。**
  决策协议加了 `"v":2`（见 `docs/agent协议版本.md`），`madelineAgent()` 的 promptHash 全变，
  差分脚本会把 12 条全部归到 `PROMPT_CHANGED`。要对比必须用新提示词重跑一次基线。


---

## 6. 验证

```
mvn -B clean verify -Dtest='!RoundtableEngineE2eTest' -Dsurefire.failIfNoSpecifiedTests=false
→ Tests run: 322, Failures: 0, Errors: 0, Skipped: 14
→ 0 Checkstyle violations
→ SpotBugs 0
→ BUILD SUCCESS
```

`PromptEvalBaselineTest` 是那条新增的 Skipped：不设 `AI_EVAL=1` 就 abort，
所以 **CI 仍然不联网、不花钱**，同时又不会因为"这个类怎么不跑"被误删。

差分脚本自身：`python3 scripts/prompt-eval-diff.py --selftest` → `pass=15 fail=0`。

## 7. 面试怎么讲（30 秒）

> 我给所有 LLM 调用加了一层评测记录，写 JSONL，带 prompt 指纹、用例 ID、步序和真实 token 用量。
>
> 关键的三个语义决定：输出为空单独记成 EMPTY 而不是失败，并且带上当时的熔断状态——
> 因为这个项目里"没拿到回复"有七种原因，以前全都只留一行 WARN，事后分不清是模型答不好还是请求没发出去。
> 拿不到的 token 记 null 不记 0，不然漏统计会伪装成省钱。
>
> 还有一条守卫：评测用例必须证明它触发了它声称的分支。这条是被一次真实事故逼出来的——
> 我有个安全用例一直是绿的，后来发现它的输入根本没命中危机正则，那条绿灯什么都没测。

**被追问"你怎么知道改完变好了"时**（这是最容易被追穿的一问，必须有实测数据）：

> 我没法直接说"变好了"，所以我先量了噪声。
> 同一份提示词连跑两遍，12 条用例协议全对，但 11 条的文字输出不一样——`plan` 那段措辞每遍都在换。
> 所以结论是：`action`/`mood` 这类结构字段可以做硬指标，文本相似度不行，一切"表达更好了"的说法
> 在没扣掉这层抖动之前都不成立。
>
> 差分脚本把每条变化归成五个桶：提示词改了、状态回归、状态修复、同提示词但输出变了（噪声）、完全一致。
> 只有前三个桶能下结论。延迟我也没敢用——同一个模型两次 p50 差了 2 倍，那量的是上游排队，不是提示词的代价。

**再补一句踩坑**（真实性最强的部分）：

> 跑基线的时候 DeepSeek 欠费，返回 200 但 body 里是 `Insufficient Balance`，
> 12 条用例 5.7 秒跑完全是 EMPTY。如果我只看"跑完了"，就会拿一份空记录当基线。
> 所以 EMPTY 和 ERROR 必须分开记，runner 也在全部不合格的时候直接失败，不给"安静地拿到一份废数据"的机会。

