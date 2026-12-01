# agent 决策协议：加版本号，并为每个字段定死默认值

> 对应面试里那个问题：**你们怎么封装业务 JSON / 协议怎么演进？**
> 这一篇讲的是一个只有两种 action、三个字段的小协议，为什么仍然值得一个专门的类。

## 1. 改之前是什么样

`MadelineAgentEngine` 里的取法是裸的：

```java
JSONObject decision = parseDecision(decisionRaw);
String action = decision.getString("action");
if ("tool".equals(action) && "polishText".equals(decision.getString("tool")) && polishResult == null) {
    JSONObject args = decision.getJSONObject("args");
    String text = args == null ? null : args.getString("text");
    ...
}
plan = decision.getString("plan");
```

四处问题，都不大，但都会在脏输出上出事：

| 问题 | 现场 |
|---|---|
| 缺字段没有确定语义 | `action` 缺失时 `getString` 返回 null，一路 null 判断走到 reply 分支——**看起来正常** |
| 脏取值静默 | `action:"search"`（还没实现的动作）同样落进 reply 分支，不留任何日志 |
| 版本无法演进 | 输出里没有版本，加字段只能赌「模型会不会老实输出」 |
| `args` 到处判 null | 漏一处就 NPE，或者把 null 传给工具 |

## 2. 改成了什么

`AgentDecision` 一个类接住解析、版本、默认值：

```java
AgentDecision d = AgentDecision.parse(decisionRaw);   // 解析不出返回 null，降级交给引擎
d.version();        // 缺失时 = 1（v1 字段集是当前字段集的子集，按 v1 读一定不会读错）
d.futureVersion();  // version > CURRENT_VERSION(2)
d.action();         // 缺失时 = "reply"
d.args();           // 永不为 null
d.isToolCall("polishText");
d.unknownAction();  // 既不是 reply 也不是 tool
d.toolWithoutName();// action=tool 但没给工具名
```

提示词也同步改了：两种输出格式都带 `"v":2`，纪律里加一条「v 固定填 2，不要省略」。
不改提示词，版本号永远是缺失状态，这个字段就是死的。

## 3. 三个决策及其理由

### 3.1 未来版本：能开口，但不能动手

```java
if (decision.futureVersion()) {
    plan = decision.plan() == null ? "直接回答对方刚才说的话" : decision.plan();
    guard.stop(DONE);
    break;   // 本轮不执行任何工具
}
```

`plan` 只是一句给模型自己看的提纲，读错了最坏是多说一句废话；
而工具调用有副作用（改了用户文字、以后可能写库）。**拿一个自己看不懂的协议去执行副作用，
比少办一件事严重得多。**

### 3.2 脏取值要留痕，不能静默降级

```java
if (decision.unknownAction() || decision.toolWithoutName()) {
    log.warn("agent 返回未识别的决策 action={} tool={}，转直接开口 userId={}", ...);
}
```

行为上和以前一样（都转开口），区别是**有证据**。以前的静默降级让排查变成猜谜：
用户说「她明明说帮我改，结果只是聊了两句」，日志里什么都没有。

### 3.3 版本读不出来时按 v1 处理，不当成错误

模型经常把数字写成字符串（`"v":"2"`），两种都认。写坏了（`"v":"two"`）就退回 v1：

- v1 的字段集是 v2 的子集 → 按 v1 读**一定不会读错字段**
- 最坏结果是「没享受到 v2 的新字段」，比整轮降级好

`"version"` 这个别名也认。读它成本几乎为零，而让模型重答一次要几百毫秒。

## 4. 怎么验证

`AgentDecisionTest`（16 条），断言的重点不是「能不能解析出 JSON」，而是**脏输出落到哪个分支**：

| 用例 | 钉住的语义 |
|---|---|
| `legacyOutputWithoutVersionIsTreatedAsV1` | 没 v 的输出按老版本解释，不能当错误 |
| `versionParsesFromNumberAndString` | `2` 和 `"2"` 都认 |
| `unparsableVersionFallsBackToLegacy` | `"two"` / `{}` 退回 v1 |
| `futureVersionIsFlagged` | v99 必须被识别 |
| `unknownActionIsDetectable` | `action:"search"` 必须能被发现 |
| `toolWithoutNameIsDetectable` | action 对但缺工具名，与未知 action 分开 |
| `missingArgsYieldsEmptyObjectNotNull` | 调用方永不判 null |
| `argsAsJsonStringStillReadable` | 上游把 args 序列化成字符串也能读 |
| `garbageReturnsNull` | 解析失败返回 null，**不自己编一个 reply** |

最后一条是个刻意的边界：解析器不该替调用方决定「解析不出来就假装是 reply」。
那是产品判断，属于引擎。

**怎么证伪**：把 `futureVersion()` 改成恒返回 false，`futureVersionIsFlagged` 失败；
把 `readArgs` 里的 null 兜底删掉，`missingArgsYieldsEmptyObjectNotNull` 失败。

## 5. 诚实说明局限

- **只有一种工具**，所以 `unknownAction` 目前只可能由模型乱写触发。协议版本真正吃到红利，
  要等工具数量上来（第二个、第三个工具）之后改字段语义的时候。
- **当前 v1/v2 的字段集完全一样**，v2 唯一的新增是「带 v 字段」本身。
  这不是空转：它把「以后的改动能否识别」这件事从不可控变成可控。
- 改了提示词 → `madelineAgent()` 的 promptHash 全变。之前的评测基线（`docs/prompt评测.md`）
  在新提示词下需要重跑一次基线，不能直接和旧 run 对比。

## 6. 面试 30 秒

> 我们那个决策协议只有两种动作、三个字段，以前是裸 `getString` 各处取。
> 问题不在啰嗦，在于**缺字段时行为是隐式的**：action 缺失、或者模型给了一个没实现的动作，
> 都会安静地落进「直接开口」分支，线上出问题时日志里什么都没有。
>
> 我把它收进一个 `AgentDecision`：每个字段有明确默认值，脏取值有专门方法识别并打日志，
> 输出带协议版本。版本比当前新的时候，**允许她开口但不允许执行工具**——
> 工具调用有副作用，拿一个自己看不懂的协议去执行，比少办一件事严重得多。
>
> 还有一条我特意没做：解析失败不替调用方决定「就当它是 reply」。那是产品选择，不该藏在解析器里。
