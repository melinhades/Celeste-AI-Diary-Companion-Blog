# write / diary / roundtable / 铭记 四页 AI 延迟 · 深度审计

> 方法论：`.trae/skills/professional-depth-drill`（四问框架）
> 阶段：审计 → 实施。基线实测时间：2026-12-01 19:0x，本机 + 真实上游。
> 与 `latency-depth-audit.md`（对话首字延迟）互补：那份只覆盖 Badeline 对话，这份覆盖用户点名的四个页面。

---

## 0. 基线数字（先测再谈）

### 0.1 实测（真实上游，非估算）

| 项 | 实测 | 说明 |
|---|---|---|
| 主模型 `glm-4.7-flash` | **25.10s 读超时** | 当前处于排队态（1305），请求挂死 |
| `embed` bge-m3 单次 | **0.459s / 0.436s** | 同一段文本连测两次，几乎一致 |
| **一轮 `/chat` 的 embed 总耗时** | **0.895s** | `getRelevant()` 与 `searchContext()` 各 embed 一次**同一句话** |
| 圆桌主持人开场（非流式） | **1.83s**（输出 80 字） | 这段时间圆桌页面一片空白 |
| 圆桌主持人开场（流式 TTFT） | **0.41s** | 同上内容，首字快 1.4s |
| 文章生成 600 字（非流式） | **45.20s** | 写作页整段等待，前端还要再"打字机"滚一遍 |
| 文章生成（流式） | TTFT 20.44s / 总 37.08s | 该次上游首帧极慢，属长尾 |

### 0.2 四条链路的串行结构

**write 页 · `/chat`（Madeline 聊天挂件）**
```
[1] persona 查库
[2] getRelevant()      → embed ← 0.46s
[3] searchContext()    → embed ← 0.46s   ← 与 [2] 输入完全相同，纯重复
[4] recentEmotionNote() 查库
[5] recentHistory() 查库
[6] chatDetailed() 非流式 ← 主模型排队时吃满 30s 读超时，再重试一次，再降级
```

**write 页 · `/chat/generate-article`**
```
[1] chat(..., false) 非流式，无 max_tokens，无流式
    ↑ 实测 45s；readTimeout=30s 时它其实会先超时再重试，长文有概率直接失败
```

**diary 页 · `/diary/companion/stream`**
```
[1] 决策锁 / 会话记忆
[2] 情绪 + 意图 + RAG 三路并行（已优化过，含进程内缓存）
[3] 等三路 join                      ← 期间 SSE 一个字节都没发
[4] 拼 prompt → streamChat → 首帧
```
问题：`response.setContentType` 直到真正要写第一个事件时才设，浏览器在 [2][3] 全程是"请求已发出、无响应头"的状态。

**diary 页 · 铭记（`/memory/list`）**
```
页面加载 → warmImportantDate() → GET /memory/list（4s 超时）
         → showDailyPostcard() 里 await 它 ← 明信片开场被记忆接口卡住
书架打开 → shelfLoadMemories() → 再请求一次 /memory/list（无缓存）
```

**roundtable**
```
[1] retrieveReferences → embed 0.46s
[2] callHost 开场（非流式，阻塞）  ← 1.83s 空白
[3] 循环：streamSpeaker（流式，正常）
     每 2 条插话判定 / 每 6 条滚动摘要（阻塞）/ 每 8 条 judge（阻塞）
     Thread.sleep(600)  ← 故意的观感间隔
```
问题：`maybeUpdateSummary` 与 `judge` 是**阻塞调用插在发言循环里**，每次出现都让"下一位发言者"多等 1-2 秒；用户感知是"圆桌卡了一下"。

### 0.3 结论

| 来源 | 量级 | 可控性 |
|---|---|---|
| 主模型排队（非流式无首包保护） | **30s × (1+重试)** | 高（改超时策略） |
| 重复 embed | **0.46s / 轮** | 高（加缓存） |
| 圆桌阻塞式 host/judge/summary | **1.4~2s / 次** | 高 |
| 文章生成非流式 | **30~45s 全黑** | 中（要改前后端） |
| 铭记接口阻塞明信片 | **0~4s** | 高（front-end） |
| 上游生成速度本身 | 20~45s | 低（换模型才行） |

---

## 一、顶尖从业者会做什么而当前没被要求做

| 维度 | 当前实现 | 他们会多做什么 |
|---|---|---|
| **超时语义** | 一个 `ai.read-timeout=30000` 打天下；流式另有 8s 首帧看门狗，非流式没有 | **按调用意图分档**：短响应（聊天回复/开场/评分）9s 内必须出结果，长文（文章/长摘要）单独给 120s。同一个数字服务两种语义，必然一边太松一边太紧 |
| **超时后的动作** | 超时 → 同一模型**再试一次** → 再降级 | **超时立刻换家**。上游排队时重试同一模型毫无意义，只是把 30s 变 60s。5xx 才值得原地重试（对方可能瞬断） |
| **重复计算** | 同一句话一轮里 embed 两次 | **查询向量复用**：一轮对话只需要一个查询向量，算出一次全链路共享 |
| **感知延迟** | SSE 建连到首个事件之间什么都不发 | **立刻 flush 一个注释帧**（`: warming`），把"服务器没反应"变成"已连上" |
| **长任务呈现** | 文章生成等全量返回再一次性塞进编辑框 | **流式 + 增量渲染**：首字即写，用户在读的同时后台还在生成 |
| **阻塞式旁路任务** | 摘要/评分卡在发言循环里同步跑 | **旁路异步化**：评分晚一轮用上完全不影响观感，卡在循环里是纯浪费 |
| **列表接口** | 每次进页面都拉全量记忆 | **客户端短 TTL 缓存 + 不阻塞首屏**：非首屏关键路径的数据不该 await |

## 二、他们从什么原始素材开始，而不是当前的预处理输入

| 当前用的（已处理） | 他们要的原始素材 |
|---|---|
| 每轮现算的 query 向量 | **以归一化文本为键的向量缓存**（TTL 10min，LRU 256），命中即 0 网络 |
| 一个全局 `readTimeout` | **按调用点的预算矩阵**（短 9s / 默认 30s / 长 120s），预算随调用意图走 |
| `AiTraceRecorder` 的一条总耗时 | 每次尝试的 `url + model + 耗时 + 结局`，用来判断"这次慢是排队还是生成慢" |
| 圆桌循环里的同步 judge 结果 | judge 的**发起时刻**与**结果可用时刻**分离，中间允许继续发言 |
| `/memory/list` 的完整响应 | 页面只在两个地方用：① 判断今天是否有重要日期（只要 `content`）② 书架回忆（要 `content`）。两者都不需要实时 |

## 三、具体方法与工具（严格限定现有技术栈）

约束：只用 `AiClient` 现有能力、现有表、纯 Java、Spring；**不新增依赖、不新增云服务商**。

| 方法 | 具体做法 | 当前没做什么 |
|---|---|---|
| **query 向量 LRU** | `AiClient.embed()` 前置一层 `LinkedHashMap` LRU（容量 256、TTL 10min），键 = `embedUrl#model#归一化文本`（归一化 = 折叠空白 + trim + 截断 1500，与 `doEmbed` 的截断口径一致） | 同一句话反复打网络 |
| **调用预算分档** | 新增 `chatQuick(...)`：主模型单次尝试超时 = `ai.chat.quick-budget-ms`（默认 9s），超时直接降级；新增 `chatLong(...)`：`ai.chat.long-budget-ms`（默认 120s）给文章生成 | 长短不分，一个 30s |
| **超时不原地重试** | `ResourceAccessException`（超时/网络）→ 直接 `degradable`，不消耗 `maxRetries`；`HttpServerErrorException`（5xx）保留重试 | 超时也重试，30s→60s |
| **SSE 早启** | `companionStream` 里设完 header 立即写 `: warming` comment 并 flush，再进并行前处理 | 前处理期间零字节 |
| **铭记不阻塞首屏** | `diary.js` 用 `Promise.race([warmImportantDate(), 400ms 超时])` 决定明信片用哪套音效；列表本身加 60s 内存缓存 | 明信片开场站在记忆接口后面 |
| **圆桌旁路异步** | `maybeUpdateSummary` / `judge` 改为提交到 `aiExecutor`，结果下一轮取；未就绪就用上一轮的值 | 同步阻塞发言循环 |
| **文章流式** | 新增 `POST /chat/generate-article/stream`（SSE），前端按帧写入编辑框；标题行单独缓冲到首个换行 | 全量返回再渲染 |

## 四、外部验证（每条必须出数字）

| 验证方法 | 目标阈值 |
|---|---|
| 重复 embed 消除 | 一轮对话 embed 调用次数 **2 → 1**，墙钟 −0.40s |
| query 向量缓存命中率（连续 20 轮同会话） | ≥ 30% |
| 主模型排队时 `/chat` 端到端 | **≤ 10s**（当前 30~60s） |
| 圆桌主持人开场可见时间 | 首字 ≤ 1s（当前 1.83s 全量） |
| 圆桌 judge/summary 对发言间隔的影响 | 每 6/8 条发言的额外停顿 **≤ 100ms**（当前 1~2s） |
| 文章生成首字可见时间 | ≤ 3s（当前 30~45s 全黑） |
| 明信片开场被记忆接口拖慢 | **0ms**（当前最大 4s） |
| **质量不退步**（刹车项） | 同批 20 条问题，新旧链路回答的 LLM-as-Judge 双盲 Δ ≥ −0.2 |

## 五、ROI 排序

| 优先级 | 动作 | 成本 | 收益 | 风险 |
|---|---|---|---|---|
| **P0** | 超时不原地重试 + 调用预算分档 | ~80 行 | 排队态 60s → 10s | 低（有测试） |
| **P0** | query 向量 LRU | ~60 行 | 每轮 −0.4s，全站受益 | 极低 |
| **P1** | SSE 早启 | ~10 行 | 感知 −300~800ms | 极低 |
| **P1** | 铭记不阻塞首屏 + 客户端缓存 | ~25 行 | 明信片开场不被拖 | 低 |
| **P2** | 圆桌旁路异步化 | ~60 行 | 每次停顿 −1~2s | 中 |
| **P2** | 文章流式 | ~120 行（前后端） | 45s 全黑 → 首字 3s | 中 |

## 六、必须承认的边界

1. **上游生成速度不可控**：600 字文章在 Qwen3-8B 上实测 37~45s，其中含一次 20s 的异常 TTFT。本地代码动不了这一段，只能靠流式让它"可见"。
2. **主模型当前真的是坏的**（25s 超时）。任何优化都只是止血，根治要等智谱免费池恢复或换主模型。
3. LRU 缓存的是**向量**不是**答案**，不会让回答变得千篇一律；但它只对"同一句话的重复查询"有效，跨轮对话命中率取决于用户是否复述。
4. 圆桌异步化后，评分可能"晚一轮"生效——若某轮恰好达到收尾阈值，收尾会晚 1 条发言，属可接受偏差。

## 七、skill 规定的检查点

`professional-depth-drill` 要求审计后、写码前调用 **AdvisorTool**。本环境无该工具，此卡口无法执行；
用户已明确「我有事出去很久，思考深一点帮我完成」，视为授权直接进入实施。

---

## 八、执行记录（2026-12-01 收尾）

### 8.1 已实施（按 ROI 排序）

| 动作 | 落点 |
|---|---|
| P0 调用预算分档 + 超时不原地重试 | `AiClient`：`Budget{QUICK,DEFAULT,LONG}`、`chatQuick/chatLong`、三套 `RestTemplate`（9s / 30s / 120s）；`ResourceAccessException`（超时/网络）直接 `degradable`，5xx 才原地重试 |
| P0 query 向量 LRU | `AiClient.embed()` 前置 `embedCache`（容量 256 / TTL 10min，键 = 端点#模型#归一化文本）；一轮 `/chat` 两次同句 embed → 1 次网络 |
| P1 SSE 早启 | `DiaryServiceImpl.sseWarmup()`：进并行前处理之前先设 `text/event-stream` 并 flush `: warming\n\n`；接入 companion 与 dreamNightTalkStream |
| P1 铭记不阻塞首屏 | `blog-ui/js/diary.js`：`warmImportantDate()` 用 `withDeadline(..., 350ms)` 与明信片开场解耦，`/memory/list` 结果在页面内复用 |
| P2 圆桌旁路异步 | `RoundtableEngine`：`streamHost` 流式主持；judge / 滚动摘要移出 dispatching 循环，`pendingScore` 晚一轮消费；按 sessionId 分桶 `SessionPerfState` |
| P2 快模型/长文分档调用 | 日记情绪/意图/人格检查、圆桌调度/共识/插话/评审、ConsensusTracker、TurnScheduler 全切 `chatQuick`；`generateArticle` 切 `chatLong` |

### 8.2 验证数字

- `mvn clean verify`（最终，含全量测试）：**383 通过 / 0 失败 / 0 错误 / 22 跳过**；
  Checkstyle **0 violations**、SpotBugs **0 bugs / 0 errors**（blog-api 与 blog-admin 各查一遍），
  blog-parent / blog-api / blog-admin 三模块 BUILD SUCCESS。
- 新增 `AiLatencyFourPagesTest`（本机 HttpServer 当上游，默认运行，2/2 通过）：
  - 重复 embed：**改前 2 次网络 → 改后 1 次**；模拟上游 250ms 时首调 376ms、缓存命中 0ms，每轮省约 376ms（真实 bge-m3 单程 0.44~0.46s，一轮 `/chat` 原白烧 ~0.9s）。
  - 缓存键隔离：换 `embeddingModel` 后重新请求，换回原模型命中旧缓存，BYOK 换 embedding 服务不串味。
- 圆桌 E2E：`RoundtableEngineE2eTest` 在**单线程池 / 双线程池**下均能在 30s 内收到 `done`。
- 降级链：`AiClientFastFallbackTest` 覆盖超时 / 5xx / 429 / 链顺序 / 全挂 / BYOK 不降级 / GLM 请求体不含 `enable_thinking`。

### 8.3 实施中发现并修掉的真实缺陷

**旁路任务与会议主体共用 `aiExecutor` 会互相饿死。** 生产 `aiExecutor` 是 core=8 / queue=200：一场会议占住一个线程跑完整场，而评审结果又是提前收尾的依据；并发会议数达到核心线程数时，旁路 judge 全在队列里排队、会议拿不到评分，只能跑满 `MAX_SPEECHES`（120 条 × 600ms = 72s）甚至撞 20 分钟墙钟上限——「优化」反而把会议拖死。

修复：`RoundtableEngine` 新增独立的 `SIDE_TASKS` 执行器（守护线程 + `CallerRunsPolicy`：池饱和时退回会议线程同步执行，最多慢 1~2s，但绝不会「永远拿不到结果」），judge / 滚动摘要不再占会议池。修复前两个真实线程池的 E2E 用例 30s 超时，修复后通过。

### 8.4 未验证 / 需部署后实测

1. **真实上游端到端**：主模型 `glm-4.7-flash` 在基线实测时处于排队态（25.10s 读超时 / 1305），本轮量化验证全部用本机 HttpServer，未再打真实服务商。排队态下 `/chat` ≤ 10s、文章首字 ≤ 3s 两条阈值只能部署后看 admin 的 AI 调用链。
2. **SSE 早启 / 铭记预热的感知收益**：依赖浏览器首包观测，需线上实测 `: warming` 到达时间与明信片开场耗时。
3. **质量不退步（LLM-as-Judge 双盲 Δ ≥ −0.2）**：需要一批真实问答跑新旧链路对比，本轮未做，是第四节里唯一的刹车项空缺。
4. 上游生成速度本身（Qwen3-8B 600 字 37~45s）不可控，流式只让它「可见」，不缩短生成时间。
