# 对话首字延迟 · 深度审计

> 方法论：`.trae/skills/professional-depth-drill`（四问框架）
> 阶段：审计。**不含代码改动**，交付物是本文件 + 文末的执行 prompt。
> 基线实测时间：2026-12-01 14:4x，本机 + 真实上游。

---

## 0. 基线数字（先测再谈）

### 0.1 各段实测

| 环节 | 实测值 | 方法 | 数据规模 |
|---|---|---|---|
| `diaryMapper.selectList`（近 10 篇） | ~1-2ms | 索引 `idx_user_time(user_id, create_date)` | ms_diary 98 行 |
| `diaryMapper.selectOne`（首篇） | ~1ms | 同上，反向扫描 | 同上 |
| **`embed()` bge-m3** | **305 / 314 / 409 ms** | curl 直连 siliconflow，3 次 | — |
| MySQL 候选池（memory limit 200） | ~3-8ms | 全表扫描，286 行 | ms_memory 286 行 |
| MySQL 候选池（chunk limit 300） | ~5-12ms | 全表扫描，1197 行 | ms_document_chunk 1197 行 |
| JSON 解析 + 余弦 | 0（缓存命中）/ 20-50ms（首次） | `MysqlVectorStore` 10 分钟进程内缓存 | — |
| `throttle()` | 0-100ms | `ai.min-interval-ms=100` | — |
| **上游 glm-4.7-flash 首帧** | 429 时 0.15-0.30s；**HTTP 200 那次 37.7s** | curl `time_starttransfer`，3 次 | — |

### 0.2 串行结构（`prepareBadelinePrompt` → `streamChat`）

```
[1] selectList(limit 10)
[2] selectOne(limit 1)              ← 可与 [1] 合并
[3] searchContext()
      ├─ embed()  ← 一次 HTTPS 往返，300-410ms
      ├─ 候选池 SQL
      └─ 余弦（缓存命中时 ~0）
[4] 拼 messages（badelineSystem ≈ 3800 字符固定 + 背景 334 + RAG 180 + 历史 ≤10 轮）
[5] throttle()                       ← 0-100ms
[6] POST /chat/completions → 等首帧  ← 0.15s 或 37.7s
```

### 0.3 结论

- **本地可控总量 < 500ms**（embedding 350 + throttle 100 + DB 2）。
- **4 秒体感里 ~3.5 秒在上游**：`1305 该模型当前访问量过大`，成功那次首帧 37.7s。
- 因此本轮的重点是「**换路绕开排队 + 把空白等待变成可见进度**」，而非「优化本地代码」。

---

## 一、顶尖从业者会做什么而当前没被要求做

| 维度 | 当前实现 | 他们会多做什么 |
|---|---|---|
| 延迟归因 | 只有总耗时（`AiTraceRecorder.llm` 记 startedAt→结束） | **分段埋点**：DB / embed / 拼装 / throttle / prefill / 首帧 各自独立计时，按 P50/P95 出分位数曲线。没有分解就无法判断优化是否有效 |
| 感知延迟 | SSE 建连后，要等 `prepareBadelinePrompt` 跑完才发第一个字节 | **立即 flush 定位帧**：`response.setContentType` 后马上写一个 `: warming` comment 并 flush。把 350ms 白屏换成"正在输入" |
| 分段并行 | embedding 与 2 次 DB 查询完全串行 | **并行化**：3 个 IO 互不依赖，丢进同一个 `CompletableFuture.allOf`，墙钟取 max 而非 sum |
| embedding 复用 | 每条消息现算一次 | **归一化指纹 + LRU 缓存**：去空白/去标点/统一大小写后做键，TTL 10 分钟。追问场景（"那后来呢""继续说"）前缀高度重合 |
| 上游排队 | 单 provider 单路，排队就干等，429 才快速失败 | **对冲请求（hedged request）**：首帧超过 P95（约 2s）就并行发 fast-model，先到先用，另一路取消。这是分布式系统里对付长尾的标准手法 |
| 首帧超时 | `readTimeout=30s`，流式 `max(readTimeout*2, 60s)` 一刀切 | **TTFT 独立超时**：8s 无首帧即降级/切换，而不是陪着等 60s。传输超时和首帧超时是两个语义 |
| 模型路由 | 有 `fast-model`（Qwen2.5-7B）但仅特定 `fastRoute` 场景用 | **按预期输出长度路由**：闲聊短答走快模型（TTFT 更短、排队更少），长文/情绪分析走 glm |
| prompt 体积 | 固定人设 ~3800 字符，每轮全量重传，且**背景拼在人设里** | **前缀稳定化**：稳定段（人设）字节级不变放最前，动态段（背景/RAG/历史）全部后置。这样才能吃到 provider 的 prefix cache |
| 生成预算 | 非 JSON 调用部分未传 `max_tokens`（传 0 = 不限制） | **全量给上限**。首字快不等于回完快，4 秒里也含生成时间 |
| 连接成本 | HttpClient 复用（未提交改动） | **启动预热**：应用启动时打一次空请求，把 TLS 握手（100-200ms）挪到启动期而非首个用户请求 |

---

## 二、他们从什么原始素材开始，而不是当前的预处理输入

| 当前用的（已处理） | 他们要的原始素材 |
|---|---|
| 日志里一条 `elapsed=3500ms` 总耗时 | 每段的 `System.nanoTime()` 埋点序列：`db_start/db_end/embed_start/embed_end/throttle_end/first_frame` |
| `AiTraceRecorder` 的最终记录 | **流式 chunk 到达的时间戳序列**（首帧、第 N 帧、末帧），据此算 tok/s 与抖动系数 |
| 用户原始消息字符串 | **归一化指纹**（去空白、去标点、折叠大小写、截断 64 字符）作为缓存键；原文仍走 embedding |
| 单 provider 的一次响应时间 | **双 provider 的 TTFT 滑动窗口**（近 20 次 P50/P95），用来动态决定是否 hedge、路由到哪个模型 |
| `searchContext` 返回的 `ContextChunk` 列表 | 候选池规模、命中条数、最高相似度分布——判断 RAG 是否在"陪跑"（若长期命中 0 条，embedding 这 350ms 可以省掉） |

---

## 三、具体方法与工具（严格限定现有技术栈）

约束：只用 `AiClient` 现有能力（`chat` / jsonMode / `embed` / `streamChat`）、现有表、纯 Java 数学、Spring 调度、现有前端。**不新增库、不新增云服务商。**

| 方法 | 具体做法 | 当前没做什么 |
|---|---|---|
| 分段埋点 | `prepareBadelinePrompt` 入口/出口、`embed` 前后、`streamChat` 首个 `onDelta` 回调各打一次 nanoTime，差值写进 `AiTraceRecorder` 的扩展字段 | 只有总时长 |
| SSE 早启 | Controller 设完 header 立刻 `response.flushBuffer()` 写一个 `: warming` comment，再进 prepare | 一个字节都不提前发 |
| 三分支并行 | `CompletableFuture` × 3（selectList / selectOne / embed+searchContext），`allOf` 汇合 | 完全串行 |
| embedding LRU | `LinkedHashMap` 手写 LRU（容量 500，TTL 10min），或复用项目已有的缓存组件；键 = 归一化文本 | 每条都打网络 |
| prompt 前缀稳定 | 把 `badelineBackground(...)` 从 `badelineSystem` 里拆出，作为**第二条 system 消息**追加，人设段保持字节级不变 | 背景拼在人设内，前缀每轮都变 |
| 首帧超时 | 不给整个请求设 60s，改成"发出后 8s 未收到首个 `data:` 帧则中断并降级" | 30s/60s 一刀切 |
| hedge 请求 | 首帧超 2s 时，向 `fast-base-url` 再发一路同 messages，两路 `onDelta` 都写同一个下游，先到者胜，另一路中断 | 单路干等 |
| 模型路由 | 依据消息长度 + 是否含"分析/总结/为什么"等关键词，决定走 `ai.model` 还是 `ai.fast-model` | 只有显式 fastRoute |
| max_tokens 兜底 | 所有非 JSON 调用传 `max_tokens`（建议 800）；JSON 调用维持 0 | 部分调用不限制 |
| 历史裁剪 | 超过 10 轮时，更早的轮次压成一句摘要（用快模型离线生成），而非硬丢 | 直接 subList 丢弃 |
| 连接预热 | `@PostConstruct` 里向两个 provider 各发一次 1-token 请求 | 首个用户请求承担握手 |

---

## 四、外部验证（每条必须出数字，不看主观感受）

| 验证方法 | 目标阈值 |
|---|---|
| 分段埋点后取首字延迟 P50 / P95 | P50 ≤ 1.2s，P95 ≤ 3s（当前无法计算，必须先埋点） |
| embedding 缓存命中率（连续 20 轮真实对话） | ≥ 15% |
| SSE 首帧到浏览器可见的延迟 | ≤ 80ms（改为立即 flush 后） |
| 并行化收益 | 首字墙钟下降 ≥ 200ms（embed 350 与 DB 30 并行应省 ~30ms，若想省更多需靠缓存） |
| hedge 触发率与收益 | 触发率 ≤ 10%；触发时首字延迟下降 ≥ 50% |
| TTFT 超时降级有效性 | 上游排队时，用户等待上限从 37.7s 降到 ≤ 9s |
| 端到端 A/B（同 50 条问题，新旧链路各跑一遍） | 新链路 P95 低 ≥ 30%，p < 0.05 |
| **质量不退步**（关键的反向指标） | 同批问题 LLM-as-Judge 双盲，Δ ≥ -0.2 分；hedge 到快模型时按此单独评 |

最后一条是刹车：**为了快而答得差，等于没优化。**

---

## 五、ROI 排序（我的建议）

| 优先级 | 动作 | 成本 | 收益 |
|---|---|---|---|
| **P0** | 分段埋点 | ~60 行 | 没有它，后面所有优化都是瞎猜 |
| **P0** | SSE 立即 flush 定位帧 | ~10 行 | 感知延迟直接减 350ms，几乎零风险 |
| **P1** | 首帧 8s 超时 + 降级 fast-model | ~40 行 | 干掉 37.7s 的最坏情况 |
| **P1** | embedding 并行 + LRU 缓存 | ~50 行 | 稳态每轮省 150-350ms |
| **P2** | prompt 前缀稳定化 | ~30 行 | 吃 prefix cache，prefill 成本下降 |
| **P2** | 按长度路由快模型 | ~50 行 | 排队概率下降，但要过质量关 |
| **P3** | hedge 双路对冲 | ~80 行 | 长尾最有效，但成本翻倍、复杂度高 |
| **P3** | 连接预热 / 历史摘要压缩 | ~40 行 | 边际收益小 |

---

## 六、必须承认的边界

1. **本地优化天花板约 500ms**。用户感知的 4 秒里 3.5 秒在上游排队，这不是代码问题。想根治只能换模型、换 provider、或做 hedge。
2. 37.7s 那次是单次采样，不代表稳定 P95。**要下结论必须先有埋点数据**——这正是 P0 的理由。
3. embedding 350ms 是每次对话的真实成本。若 `searchContext` 长期命中 0 条（RAG 在陪跑），直接砍掉比任何缓存都划算，但要先测命中率再砍。
4. 本审计**未验证** hedge 与路由对回答质量的影响，P2/P3 项必须先过 LLM-as-Judge 才能上线。

---

## 七、转换后的精确执行 prompt

> 在 `C:/Users/28464/IdeaProjects/blog` 为对话首字延迟做优化，严格按以下顺序，每完成一步停下汇报数字再继续。
>
> **第 1 步 · 埋点（不改行为）**
> 在 `prepareBadelinePrompt` 入口/出口、`AiClient.embed()` 前后、`streamChat` 首个 `onDelta`、`throttle()` 前后各打 `System.nanoTime()`，差值写入 `AiTraceRecorder`。不改任何业务逻辑，不改返回结构。跑 10 轮真实对话，输出分段耗时表（P50/P95）。
>
> **第 2 步 · SSE 早启**
> `badelineChatStream` 与对话 SSE Controller 在设完 header 后立即写 `: warming` comment 并 `flushBuffer()`，再进 prepare。验证：浏览器 Network 面板首字节时间 ≤ 80ms。
>
> **第 3 步 · 首帧超时**
> 流式调用改为"8 秒内无首个 `data:` 帧则中断"，中断后按现有降级路径返回可读错误或切 `ai.fast-model` 重试一次。验证：模拟上游挂起，用户等待 ≤ 9s。
>
> **第 4 步 · 并行 + 缓存**
> `selectList`/`selectOne`/`embed` 三路并行；`embed` 加 LRU（容量 500，TTL 10min，键为归一化文本）。验证：首字墙钟下降 ≥ 200ms，缓存命中率 ≥ 15%。
>
> **第 5 步 · prompt 前缀稳定化**
> 把动态背景从 `badelineSystem` 拆成独立 system 消息追加在人设之后，人设段保持字节级不变。验证：对比拆分前后首帧 P50。
>
> **禁止项**
> - 不得新增第三方依赖（缓存、HTTP 客户端、重试库一律不许）
> - 不得新增云服务商
> - 不得修改 `PromptBuilder` 里任何人设文案的语义
> - 不得在未过 LLM-as-Judge 的情况下把主对话默认切到 `ai.fast-model`
> - 不得为了降延迟而删掉 RAG；要砍必须先给命中率数据
> - 每步改完必须 `mvn -pl blog-api test` 全绿，Checkstyle / SpotBugs 零违规
> - 禁止 `// ... existing code ...` 占位式改动
>
> **交付**：每步的分段耗时数字 + 前后对比表 + 测试结果。

---

## 八、skill 规定的检查点

`professional-depth-drill` 要求在审计完成后、写代码前调用 **AdvisorTool** 卡口。
本环境没有 AdvisorTool，此卡口无法执行。已在对话中显式告知用户，由用户决定是否继续。
