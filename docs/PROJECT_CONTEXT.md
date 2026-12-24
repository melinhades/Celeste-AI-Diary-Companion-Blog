# 项目记忆 · Celeste 博客与 AI 日记

## 快速恢复

> 2026-12-15 根据 `72812e9` 核对目录、页面入口、路由和 CI。模块、调用链或运行方式变化时更新本文。临时进度、进程状态与密钥不写入长期记忆。

1. **确认现场**。在仓库根目录运行 `git status --short --branch`、`git log -5 --oneline`。用 `git diff --stat` 和 `git diff --cached --stat` 区分未暂存与已暂存的改动。保留已有工作，结合用户交接信息确定本次任务。
2. **定位模块**。前端从 `blog-ui/<页面>.html` 的脚本标签查起，普通请求看 `js/api.js`，流式请求还要搜 `apiFetch`、`EventSource`。后端从 `blog-api/src/main/java/com/mszlu/blog/` 查起，启动类为 `BlogAPP`（8888）。后台独立启动，入口为 `blog-admin` 中的 `AdminApp`（8889）。
3. **按任务选读**。下表 JS 文件位于 `blog-ui/js/`，控制器位于对应模块的 `controller/`。

| 任务 | 代码入口与调用链 |
|---|---|
| 书架查找、周月快照 | `shelf.js` → `DiaryApi.searchDays` → `POST /diary/search`。仅当前账号普通日记，按创建时间和 ID 倒序。检索用本地日期，回顾单独遍历近 30 天。离线回归见 `tools/test-shelf-search.py` 和 `DiarySearchTest` |
| 日记草稿、恢复、换号 | `diary.js` → `js/lib/diary-draft.js`。保存与困境检测共用本页输入，离线回归见 §11 |
| 日记陪写、断流 | `diary.js` → `/diary/companion/stream` → `DiaryController` → `impl/DiaryServiceImpl`。补帧见 §6 和 [断流续读](断流续读.md) |
| Madeline 工具调用 | `diary.js` → `/agent/madeline/stream` → `AgentController` → `service/ai/madeline/` |
| 长期记忆、召回 | `impl/MemoryServiceImpl.searchContext()` → `service/vector/`。先确认生效的 profile 和向量存储，见 [分块与检索](分块与检索.md) |
| 多角色圆桌 | `roundtable-1/2/3.js` → `RoundtableController` → `service/ai/roundtable/RoundtableEngine`。角色提示词在 `resources/prompts/roundtable/` |
| 人物操作手感 | `celeste-character.js` 负责输入缓冲、跳跃、冲刺和攀爬。各场景用 `createFixedStep` 推进物理。见 [角色引擎规格与验证](../specs/celeste-character-engine/spec.md)，回归命令为 `node --test blog-ui/tests/character-movement.test.js` |
| BerryOS 白噪音 | `cassette.html` → `cassette.js`（混音台和水下滤波，使用 `gapless-audio.js` 的可选输出）→ `cassette-madeline.js`（场景、水、角色）和 `cassette-granny-laugh.js`（点击笑声）。不加载对话层。见 [Cassette 测试交接](CASSETTE_TEST.md) |
| 文章发布与阅读 | `write.html`、`article.html` → `/articles` → `ArticleController` → `impl/ArticleServiceImpl`。自定义 SQL 查 `resources/com/mszlu/blog/dao/mapper/ArticleMapper.xml` |
| 后台权限、AI 调用记录 | `blog-admin/src/main/java/com/mszlu/blog/admin/` 下的 `config/SecurityConfig` 和 `controller/AiTraceAdminController` |

改前端先看 §4 的资源版本规则，改后端按 §8、§11 选测试。更多专题见 [文档导航](README.md)。

## 1. 一句话定位

《蔚蓝》(Celeste) 主题的 **AI 日记伴侣 + 博客站**：用户写日记，AI 角色 Madeline 陪写、聊天；再扩展出 Badeline（梦境/镜面）、Oshiro（商店）、五人圆桌辩论、实时聊天室、BerryOS 桌面、PPT 播放器、电话亭唱歌等一整套氛围化页面。

- 非官方同人作品，非商业，美术/音乐/字体版权归 Extremely OK Games；被人要求下架需立即处理。
- 仓库：`melinhades/blog`，分支 `master`，Conventional Commits 风格提交。

## 2. 技术栈与运行形态

| 部分 | 技术 | 端口 |
|---|---|---|
| `blog-api`（核心 API） | Java 17 + Spring Boot 3.2.6 + MyBatis-Plus 3.5.11 | **8888** |
| `blog-admin`（后台） | Spring Boot + Spring Security（表单登录 + RBAC） | **8889** |
| `blog-ui`（前端） | 原生 HTML/CSS/JS + 全局版 Vue3，**无构建**，通过 HTTP 访问 | 任意静态服务 |

- 存储：MySQL（库名 `blog`，表前缀 `ms_`）；Redis 用于 token/缓存。
- AI：OpenAI 兼容协议，默认 SiliconFlow（Qwen2.5-7B 对话 + bge-m3 向量）；本机可用智谱 GLM-4.7-Flash 作主对话。
- 图片：Cloudflare R2（S3 兼容，`r2.enabled`），关闭或配置不全时自动回退存数据库。
- 线上部署：前端 Cloudflare Pages（`blog-ui/_headers` 控缓存）+ 后端 Render（根 `Dockerfile`）+ TiDB Cloud（强制 TLS）+ Upstash Redis。`cloudflare-keepalive/` 是防休眠 worker。

## 3. 目录地图（只列需要知道的）

```
blog/
├── blog-api/                    核心后端
│   ├── config/application-local.properties   # 本机私有 AI 配置（gitignore，./config 外部配置）
│   └── src/main/
│       ├── java/com/mszlu/blog/
│       │   ├── controller/      23 个 REST 入口（见 §5 路由表）
│       │   ├── impl/            业务实现（Diary/Chat/Memory/Feather/Notification…）
│       │   ├── service/ai/      AiClient、PromptBuilder、madeline/、roundtable/
│       │   ├── service/diarychat/  情绪抽取、意图分类、人设校验、打断管理
│       │   ├── service/vector/  RAG 向量抽象（RetrievalScorer 打分：相似度+时间衰减+配额）
│       │   ├── dao/{mapper,pojo,dos}
│       │   ├── handler/         AllExceptionHandler、LoginIntercepter(JWT)
│       │   ├── utils/           JWTUtils、R2Utils、UserThreadLocal（注意在 utils！）
│       │   └── config/          TraceIdFilter、SchemaInitializer、ConfigValidator、线程池…
│       └── resources/
│           ├── application.properties     # 主配置（AI/Redis/RAG/缓存参数都在这）
│           ├── application-dev.properties # gitignore，含真实 Key
│           ├── application-prod.yml       # 生产：TLS、Hikari keepalive、安全头
│           ├── prompts/  lore/            # 提示词与世界观素材
│           └── sql/  db/                  # 增量迁移脚本
├── blog-admin/                  后台管理（内容/AI 调用链可视化/用户）
├── blog-ui/                     前端全部（页面 + js + css + celeste-* 素材）
├── tools/                       维护脚本（README 生成、字体分片、资源指纹、评测差分、布局契约）
├── docs/                        文档（入口 docs/README.md：按用途分组、标注历史/当前）
├── specs/, .trae/specs/         规格与任务拆解（按特性命名）
└── README.src.md → README.md    长文 README（src 是源，构建出 md）
```

**结构约定（2026-12-08）**：脚本统一在 `tools/`，`scripts/` 已移除；根目录不再新增散落文件，
白名单与「已知历史遗留」由 `tools/check-repo-layout.py` 维护，CI 有一步跑 `--check`；
新增文档必须同步更新 `docs/README.md` 导航（脚本会校验导航里的链接真实存在）。
被 `.gitignore` 忽略的本地文档不要写进导航链接，GitHub 上打不开。

## 4. 前端约定（最容易踩坑的地方）

- **无构建**：改完刷新即可。`index.html` 等通过 `<script src="js/x.js?v=YYYYMMDDx">` 指纹破缓存；**改 JS 必须同步改 `?v=`**，否则线上/本地看到旧代码（`js/api.js`、`js/seed.js` 的指纹是大坑）。
- 大页面按功能拆多个 JS：`diary-1.js` / `diary-2.js`、`index-1.js` / `index-2.js`、`roundtable-1..3.js` 等；日记页依次加载 `diary.js`、`diary-1.js`、`diary-2.js`，三者都生效。
- 普通请求用 `api(path, method, body, timeoutMs)`，上传和 POST 流用 `apiFetch`。`js/api.js` 中的 `resolveApiBase` 只允许 HTTP localhost / 127.0.0.1 访问 `http://localhost:8888`，HTTPS 主站 `instapix.icu` 和 `www.instapix.icu` 访问正式 API。其他来源默认禁用后端。新增测试环境时同时核对 HTTP、EventSource、WebSocket 和后端来源白名单。
- 保存请求携带草稿版本 requestId。DiaryWrites 使用 ms_diary_receipt 在主库事务内去重，ms_diary_cleanup 记录待清理的外部日记向量。删除在主库事务清日记、分片及有 source_diary_id 的独立记忆，迟到的索引写入须验证日记仍存在。历史无来源记忆保留。初始化见 sql/diary-writes.sql 与 SchemaInitializer。
- 日记登录后以 `/users/currentUser` 返回的 ID 定位 `diaryDraft:v1:<id>`。同一令牌已验证过且浏览器支持 Web Crypto 时，网络中断可凭摘要读取本机草稿。编辑时 250 ms 防抖，隐藏或离开时补写。切换账号禁止旧页继续发送请求。另一个标签页修改了本机版本时，先复制当前内容再刷新。
- 旧版 `diaryUnsaved`、`jbook-*` 没有可靠归属，不自动迁移、不扫描、不清除。仅在本人独用且确认归属的原设备上，可从浏览器开发者工具的「应用 → 本地存储」查看原站点旧值，手动复制自己确认的内容。草稿是浏览器本地明文，使用共享设备时应隔离浏览器配置文件。
- 页面 ↔ 主脚本：

| 页面 | 主要脚本 |
|---|---|
| `index.html` 首页 | `index-1/2.js`、`index-bird.js`、`seed.js` |
| `diary.html` 日记本 | `diary.js`、`diary-1/2.js`、`feather-game.js`、`badeline-panel.js` |
| `shelf.html` 书架/梦境/心之门 | `shelf.js`、`celeste-mirror*.js`、`badeline-crawlout.js`、`dream-birds.js` |
| `write.html` 写作 | `write-1/2/3.js`、`write-madeline.js` |
| `shop.html` Oshiro 旅馆 | `shop.js` |
| `me.html` 个人空间 | `me.js` |
| `roundtable.html` AI 圆桌 | `roundtable-1..3.js` + scenes/portraits/sfx/voice |
| `messages.html`、`celeste-farewell-remembered-demo.html` 聊天室 | 共用 `messages.js`，后者还加载 `memorial-multiplayer.js` |
| `berryos.html` 桌面 + PPT 播放 | `pptgen.js`、页面内联逻辑 |
| `payphone.html` / `sing.html` 唱歌 | `payphone.js`、`sing-v5.js`、`melody.js`、`sing-studio.js` |

- 全局字体：**Renogare + CelesteZH**；只有 `#gameDialogName` 用 Press Start 2P。
- 素材路径陷阱：`celeste-sounds/madeline/...` 中间有 `madeline/` 一层。
- GIF 像素小人**不要用 canvas 扫描自动定尺寸**（每帧透明边不同会抖动），写死像素值（Madeline 现为 56px）。

## 5. 后端路由表（根路径）

`agent`（Madeline 工具调用 SSE）、`articles`、`categorys`、`chat`、`comments`、`diary`、`feather`、`images`、`likes`、`login`/`logout`/`register`、`memory`、`notifications`、`persona`、`ppt`、`proactive`、`realtime-chat`（SSE 真人聊天）、`roundtable`（SSE 多角色辩论）、`tags`、`upload`、`users`、`test`。

`diary` 下关键端点：`companion`(+`/stream`)、`list/count/detail`、`daily-postcard`、`bubble`、`summary`、`snap-reflect`（月快照感言）、`emotion-analyze`、`oshiro-chat`、`heart-crystal`、`dream`、`dream-night-talk`、`badeline-chat`(+`/stream`)、`emotion-stats`、`emotion/update|current`。

## 6. AI 体系要点

- **AiClient**：OpenAI 兼容统一出口，主模型 / fast 模型（情绪抽取、意图分类等前处理）/ embedding 三套端点可分别配置。内置：全局最小间隔节流（`ai.min-interval-ms`）、429 指数退避（2s→4s→8s）、熔断（5 次失败开 30s）、仅 5xx/超时重试。
- **BYOK（用户自带 Key）**：`ms_sys_user.api_key / api_provider`，为空回落系统 Key；`api-key-setup-enhanced.html` 负责录入 + 探测。
- **PromptBuilder**：常用提示词构建入口（chat、日记陪写、明信片、Oshiro、Badeline…）。改人设/口径先来这里。
- **Madeline Agent**（`service/ai/madeline/`）：工具调用循环 + SSE（step/emotion/delta），已接润色工具。
- **圆桌引擎**（`service/ai/roundtable/`）：Session CAS 起跑门、连接代际（防旧连接误杀新连接）、3 秒重连宽限回放、分块推送 + 前端按自然节奏打字、ConsensusTracker 提取共识/分歧。
- **情绪体系有两套，别混**：日记页 7 值（默认/可爱/不安/不开心/惊讶/怨恨/无语，非法回落默认）；Badeline 15 态（回复前缀 `[emotion:xxx]` 驱动立绘 + 语音）。
- **RAG**：`MemoryServiceImpl.searchContext()` → `ContextChunk{source,text,label,relevanceScore}`；打分含相似度阈值 0.3、时间衰减 τ=30 天、分源配额 memory/diary/lore = 0.4/0.4/0.2。
- **向量存储（双实现，可切）**：接口 `service/vector/VectorStore`。
  - `MysqlVectorStore`（dev 默认）：TEXT 列存 JSON 向量 + 进程内 30 分钟分片缓存 + **按时间倒序的 200/300/500 候选窗口**（不是全表扫描）；`rag.recall.*` 有 2000 硬上限钳制，缓存片上限 512 + LRU 淘汰。三个集合都必须带 ORDER BY，否则窗口被最早的数据占满。
  - `MilvusVectorStore`：HNSW + COSINE，按 `user_id` 标量过滤做 ANN → 按主键回 MySQL 回表 → 同一份 `RetrievalScorer` 精排；异常熔断 60s 自动降级 MySQL；启动异步回填存量向量。
  - 开关 `rag.vector.store`：`application.properties` 默认 `mysql`；**`application-prod.yml` 默认 `milvus`**，可用 `RAG_VECTOR_STORE` 覆盖。
  - 是否真的装配 Milvus 由 `config/MilvusEnabledCondition` 判定：开关 = milvus **且** 注入了 `MILVUS_TOKEN` 或非回环 `MILVUS_HOST`。缺配置时退回 MySQL 并打 WARN——否则每次检索都会先撞一次连接超时才降级。
  - Milvus 起法：`docker compose -f docker-compose.milvus.yml up -d`。
  - **坑**：`milvus-sdk-java` 传递依赖带进 `jackson-dataformat-xml`，会让 Spring MVC 把所有接口的响应变成 XML，pom 里已排除，别去掉。`springdoc` 也验过不带它（`OpenApiContractTest` 有断言）。
- **SSE 断流续读**：`service/ai/SseReplayBuffer`（进程内，轮次校验 + 容量淘汰 + 5 分钟保留）。
  - `SseReplayMirror` / `RedisSseReplayMirror`：`sse.replay.mirror=redis` 时把**已完成轮次**的快照写 Redis（默认 `memory` 零依赖）；实例重启/多实例时本地无记录会回源补发。LIVE 帧不做外部持久化。
  - 后端 `DiaryServiceImpl` 首帧发 `meta`（sessionId/turnId），每帧带 `id: <seq>`；`GET /diary/companion/stream/replay` 按 afterSeq 补帧。
  - 前端 `diary.js` 解析 `id:`/`meta`，`reader.read()` 断流时先试一次 replay，不可用才回退整段接口。圆桌有自有的「连接代际 + 重连宽限补发」，语义不同，**不要套用**这套单轮 afterSeq 模型。

## 7. 配置与密钥（不要写进文档、不要提交）

- `spring.profiles.active=dev`（`application.properties` 里写死），本机可加 `,local` 激活 `blog-api/config/application-local.properties`。
- 真实 Key 所在（**均被 .gitignore 忽略**）：`application-dev.properties`（SiliconFlow）、`blog-api/config/application-local.properties`（GLM 主对话 + 图片）。
- 生产靠环境变量：`JWT_SECRET`、`MYSQL_*`、`R2_*`、`AI_*`；`application-prod.yml` 里禁止写 `spring.profiles.active`（会抛 `InvalidConfigDataPropertyException`）。
- `SchemaInitializer` 启动时幂等补列，新增字段建议同时在 `resources/sql/` 放迁移脚本。

## 8. 质量门

- `mvn verify` 即全量校验：编译 + 单测 + **Checkstyle**（`checkstyle.xml`，verify 阶段 failOnViolation）+ **SpotBugs**（Medium 阈值，`spotbugs-excludes.xml`）。
- 测试：`blog-api/src/test` 下 50+ 个测试类，覆盖鉴权链、圆桌引擎、情绪管线、RAG 打分、向量兜底、SSE 回放、静态资源门禁（`WebAssetVersionTest`）、架构约束（`ArchitectureTest`）。
- **`RoundtableEngineE2eTest` 不依赖外部 AI**：它用脚本化 `ScriptedAiClient`，纯内存可跑。CI 里若仍写着「依赖外部 AI 所以跳过」，那是旧注释，别照抄。
- 评测：`ContextRetentionBenchTest` 默认跑并出 `target/context-retention-report.md`；`EvalSummaryTest` 出 `target/eval-summary.md`；`RAGEvalTest` 需 `-Deval=true`；`LlmJudgeBlindEvalTest` 是 opt-in 骨架（`-Deval.judge=true`），**尚未接线，开启会显式抛错**。汇总见 `docs/EVAL_RESULTS.md`。
- CI：`.github/workflows/ci.yml`（Node 22 跑角色移动、请求环境、台词分段，JDK 17 排除 `RoundtableEngineE2eTest`，完整参数见工作流）、`qodana_code_quality.yml`（Qodana 基线扫描）。

## 9. 近期已入库的变更

| 提交 | 已落地内容 |
|---|---|
| `134df2c` | Milvus 云端验证与生产默认切换，实际启用条件见 §6 |
| `d6ebbbf` | SSE 续读、OpenAPI、评测汇总与静态资源检查 |
| `c2269ed`、`74083c4` | 分享页 `blog-ui/promo.html`、预览素材 `blog-ui/promo/`、无扩展名推广链接 |
| `72812e9` | 统一工具目录、文档导航、仓库布局检查 |

用 `git show --stat <提交号>` 查询所涉文件。当前待办以本次任务和工作区为准。

## 10. 协作铁律（血泪教训，改代码前必看）

1. **先读再信**：改完必须重读文件核实，IDE 的 diff apply 会静默失败。
2. **禁止 `// ... existing code ...` 占位进真实文件**（曾顶掉常量对象导致运行时崩）。
3. 整段替换函数时确认旧函数残躯删干净（曾出现新旧函数并存导致语法错误）。
4. 删 HTML 元素前先搜 JS 引用，必要时加 null 防护。
5. 改 JS 记得同步 `?v=` 指纹。
6. 后端接口 404 先确认 8888 是否重启。
7. 编译报「找不到符号」多半是包路径（`UserThreadLocal` 在 `utils` 不在 `common.cache`）。
8. 构造器报参数不匹配 → `@AllArgsConstructor` 字段顺序即参数顺序。
9. 用户说「提交」时，按功能分块拟 Conventional Commits 信息。

## 11. 常用命令

```bash
# 后端（根目录）
mvn -q -pl blog-api spring-boot:run                 # 8888
mvn -q -pl blog-admin spring-boot:run               # 8889
mvn clean verify -B                                 # 编译+单测+Checkstyle+SpotBugs
mvn test -pl blog-api -Dtest=ClassName              # 单个测试
python tools/check-repo-layout.py --check           # 根目录/工具目录/文档导航布局门禁（CI 同款）

# 前端回归（仓库根目录）
node --test blog-ui/tests/character-movement.test.js blog-ui/tests/api-environment.test.js
node blog-ui/tests/madeline-segmentation-invariants.js
# 本地可选，需 Python playwright 和 Chromium。静态页面及合成请求全部拦截，无需后端
python tools/test-diary-drafts.py

# 前端（仓库根目录运行，浏览器打开 http://localhost:8080/）
python -m http.server 8080 --bind 127.0.0.1 --directory blog-ui
```

**本地运行注意**：先确认 MySQL、Redis 及 §7 的配置。仅 `localhost` 和 `127.0.0.1` 会让 `api.js` 选用本机 API，局域网 IP 和 Pages 预览域名默认不访问后端。根目录 `blog_backup.sql` 含 `DROP TABLE`，只在确认可清空的隔离库中导入。增量变更查 `blog-api/src/main/resources/sql/`、`db/` 和 `SchemaInitializer`。

## 12. 文档索引（已存在，别重复造）

| 文件 | 内容 |
|---|---|
| `docs/README.md` | **文档唯一入口**：按用途分组、标注「当前/历史/生成物」、本地不入库清单 |
| `README.src.md` / `README.md` | 全景说明、架构图、功能详解、部署（src 是源） |
| `blog-ui/AI交接文档.md` | 2026-08-30 前端交接（**已部分过时**，仅作历史） |
| `TROUBLESHOOTING.md` / `CONTRIBUTING.md` | 排障与贡献规范 |
| `docs/celeste-*.md` | 各场景移植/反编译/粒子/镜面等实现研究 |
| `docs/*audit*.md`、`docs/dream-system-review.md` | 代码/提示词审计报告 |
| `specs/celeste-character-engine/` | 角色引擎规格 + 任务拆解 |

> 冲突时以**代码实际状态**为准，文档只作线索。
