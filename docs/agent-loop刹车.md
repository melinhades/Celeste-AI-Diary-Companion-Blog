# agent loop 刹车改造

> 改造日期：2026-11-30
> 起因：面试复盘指出「agent runtime 深度不够，说不清 loop 卡死怎么解决」。
> 这里记的不是方案讨论，是把方案真正落地到代码的那部分——包括改了什么、为什么这么改、怎么证明它不会再卡。

## 一、改之前，代码里缺什么

`MadelineAgentEngine` 是 Madeline 的工具决策循环：LLM 输出 JSON 选 `tool` 还是 `reply`，调工具、回注结果，直到模型决定开口。

改造前它只有**一道**刹车：

```java
private static final int MAX_STEPS = 6;
for (int step = 1; step <= MAX_STEPS; step++) { ... }
```

对着"卡死"这个现象拆，缺三样：

| 缺什么 | 会怎么坏 |
|---|---|
| 墙钟超时 | 某次 `aiClient.chat` 迟迟不返回，循环卡在第 2 步，永远到不了第 6 步上限。用户看到的是转圈，最后被网关掐成 504 |
| 无进展检测 | 工具失败时 `polishResult` 保持 null，模型会一直用同样参数重试，6 步全耗在同一个失败调用上 |
| token 预算 | 步数相同消耗可以差十倍（工具结果越长越回注上下文），只数步数等于放任单场会话烧穿额度 |

另有两处"看起来不是问题"的问题：

- **终止原因不可见**。循环退出后只有一句 `plan == null` 判断，日志里分不清是步数用完、解析失败还是上游挂了。卡死之后的可观测性比卡死本身更重要——只报"失败了"，下次还是不知道从哪修。
- **所有消息都进循环**。包括"在吗"这种寒暄。模型在循环里会觉得"我什么都没干"，于是反复找一个不需要工具就能回答的问题，这是空转最廉价的来源。

## 二、改成了什么样

### 1. 新增 `AgentLoopGuard`（`service/ai/AgentLoopGuard.java`）

放在 `service.ai` 而不是 `madeline` 包下：刹车是 runtime 层能力，跟"这次跑的是 Madeline 还是圆桌"无关。

一场对话一个实例（有状态，不是 Spring bean）。四道刹车：

| 方法 | 治什么 | 触发后 |
|---|---|---|
| `beforeStep()` | 墙钟 / 预算 / 步数 | 返回终止原因，调用方退出循环 |
| `recordSignature()` | 空转（同参数重复调同一工具） | 返回连续重复次数，2 次提示、3 次中断 |
| `recordUsage()` | token 累计 | 撞预算后由 `beforeStep` 拦 |
| `remainingMs()` | 时间余额 | 工具调用前判断"还够不够跑一次" |

**时间可注入**。构造器接收 `LongSupplier nanoClock`，生产传 `System::nanoTime`，测试传假时钟：

```java
AgentLoopGuard(String name, int maxSteps, long deadlineMs, int tokenBudget, LongSupplier nanoClock)
```

没有这一条，45 秒的墙钟用例就没法写——不可能真等。**可测试性设计的经典问题：时间不可注入 = 超时逻辑不可测。**

### 2. `MadelineAgentEngine` 接入

决策循环从 `for (step <= MAX_STEPS)` 改成 `while (true)` + guard 控制，因为刹车条件不止步数一个。

关键路径：

```
beforeStep()  → 有刹车就退
enterStep()
chat()        → recordUsage(上下文 token + 输出 token)
决策解析失败  → 转 reply（降级，不重试）
要求调工具    → recordSignature()
                  repeat >= 3 → STAGNANT 中断
                  repeat == 2 → 不执行工具，注入"你已经试过了"提示
                  remainingMs < 6s → 跳过工具，直接开口
                  否则执行工具
reply         → 正常收口
```

三个设计决定，比刹车本身更值得讲：

**① 重复不直接杀，先注入提示。**
第二次相同调用时不执行工具，往上下文塞一句"你刚刚已经用相同参数调用过 polishText，结果没有变化"。多数模型收到这句会自己换方案。这是降级阶梯里最便宜的一级：一次额外调用，用户无感。到第三次才判定空转中断。

**② 超时返回结果，不抛异常。**
抛异常整个循环就崩了，用户看到 500；返回带原因的终止，上层还能降级成"我查了下但没查全"。所以 `stop()` 是记录原因，不是 throw。

**③ 每种刹车返回不同的终止原因。**

```java
public enum Termination { RUNNING, DONE, MAX_STEPS, DEADLINE, BUDGET, STAGNANT, CLIENT_GONE, ERROR }
```

`stop()` 幂等，保留第一个真实原因——后续的 stop 不覆盖，否则日志归因会失真。

### 3. 降级对用户可见

新增 `notice` SSE 帧，前端 `diary.js` 解析后渲染成一行小字（`.agent-notice`）。

改造前是**静默降级**：用户拿到一个不完整的回答，却以为她已经尽力了。这是最差的一种降级——它让用户基于残缺信息做决定。

位置刻意放在正文推完之后：如果终态流式失败会走 503/error，先发 notice 再发 error 会让用户收到自相矛盾的两个信号。

### 4. 任务路由（第五道防线）

`needsDecisionLoop(String)`：短且命中寒暄词表的消息不进决策循环。

```java
String key = trimmed.toLowerCase(Locale.ROOT).replaceAll("[\\p{Punct}\\s，。！？、~～…]", "");
return !GREETING_TOKENS.contains(key);
```

判定刻意保守：超过 12 字一律进循环。误判有内容的请求为寒暄，代价远大于多跑一次决策。

这一条的价值不在省一次调用，而在**从源头掐掉一类空转**：不需要工具的任务进了 agent loop，模型必然会去找工具。

### 5. 圆桌会议补墙钟（`RoundtableEngine`）

`MAX_SPEECHES = 120` 管"最多跑多少条"，管不了"最多跑多久"——上游变慢时 120 条可以被拉到一个多小时。补 `MEETING_DEADLINE_MS = 20 分钟`，并把退出原因写进日志 + 广播 notice。

## 三、怎么证明它不会再卡

新增两个测试类，25 条用例。测法本身是这次改造的重点：

### `AgentLoopGuardTest`（14 条）

假时钟推进，验证四道刹车各自独立生效：

- `deadline_tripsEvenWhenStuckOnFirstStep`：只走 1 步就被墙钟拦下 —— 这是"只加 maxSteps 治不了 hang"的可执行证明
- `deadline_hasPriorityOverMaxSteps`：两个条件同时满足时报时间到，因为时间不可回收
- `recordSignature_resetsOnChange`：a→b→a 不算连续重复，说明指纹只能抓"原地打转"，抓不到"两个状态震荡"——后者要靠步数上限兜
- `stop_isIdempotent_keepsFirstReason`：后续 stop 不覆盖首个原因
- `tripped_excludesNormalCompletion`：DONE 不算刹车，不该给用户发降级提示

### `MadelineAgentEngineTest`（11 条）

用桩工具构造每一种坏法，断言的不是"返回值等于多少"，而是四条性质：

1. **它在多少步内终止** —— `verify(aiClient, atMost(DEFAULT_MAX_STEPS)).chat(...)`
2. **终止原因对不对** —— 工具永远失败时，`polishTextTool.run` 只被调用 1 次（第 2 次起被指纹拦）
3. **用户有没有被告知** —— 响应体含 `event: notice`
4. **终止之后是否还有可用回复** —— 响应体含 `event: delta`

这就是 agent 测试和接口测试的分界线：**agent 输出不确定，所以断言"性质"而不是"相等值"。**

最典型的一条：

```java
@Test
void invariant_decisionCallsNeverExceedStepLimit() {
    // 每次参数都微调：指纹不重复，只有步数上限能兜（震荡型空转）
    when(aiClient.chat(anyList(), eq(true))).thenAnswer(inv ->
        "{\"action\":\"tool\",\"tool\":\"polishText\",\"args\":{\"text\":\"" + System.nanoTime() + "…\"}}");
    ...
    verify(aiClient, atMost(AgentLoopGuard.DEFAULT_MAX_STEPS)).chat(anyList(), eq(true));
    assertTrue(text(resp).contains("event: delta"), "耗尽步数后仍须开口");
}
```

不管桩怎么坏，调用次数不超过上限、且必有正文 —— 把可终止性当成不变量来测，比逐条校验输出更能兜住未知的坏法。

## 四、验证方式

```bash
mvn -B verify -Dtest='!RoundtableEngineE2eTest' -Dsurefire.failIfNoSpecifiedTests=false
```

结果：`Tests run: 208, Failures: 0, Errors: 0`，Checkstyle 0 violation，SpotBugs 通过。

测试类总数 28 → **30**（原 28 个 `*Test.java` + 新增 2 个）。

## 五、没做的事（主动交代）

| 没做 | 为什么 |
|---|---|
| 工具级硬超时（CompletableFuture + 独立线程池） | `AiClient` 本身有 `readTimeout=30s` 兜住单次调用；再加一层线程池会引入线程泄漏风险，收益不匹配。当前用"剩余时间不足就不启动工具"覆盖同一场景 |
| checkpoint / 断点续跑 | 单轮对话场景不需要，圆桌会议才需要；先把刹车做对 |
| 逐步 trace 落盘 | 目前只有 `AiTraceRecorder` 记录调用用量，没有每步的状态快照。要做归因的话这是下一步 |
| 语义级进展检测（判断"这一轮有没有带来新信息"） | 当前指纹是"参数 + 工具名"的精确匹配，抓不到"参数微调但语义重复"的情况。这类只能靠步数上限兜 |

## 六、30 秒讲法

> agent 的 loop 我原来只有步数上限一个约束，复盘之后补成了四道刹车。
>
> 因为卡死是三种病：挂住，是某个调用没超时，步数上限治不了——它卡在第 2 步就到不了第 6 步；空转，每轮都很快返回但状态没变，超时永远不触发；死循环，同参数反复调同一个工具。
>
> 所以加了墙钟、无进展检测、token 预算三道，再加一道任务路由：寒暄类消息根本不该进 loop。
>
> 两个细节我比较在意。一是重复调用不直接杀，先往上下文注入"你已经试过了"，多数模型会自己换方案，第三次才中断。二是每种刹车返回不同的终止原因，因为卡死之后的可观测性比卡死本身更重要。
>
> 落地成 25 条用例。测法上有个关键点：时间必须可注入，不然 45 秒的墙钟用例没法写。断言也不是"它没卡死"，而是"它在 N 步内终止，并告诉我为什么终止"。
