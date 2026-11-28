# 项目上下文速记（PROJECT CONTEXT）

> 用途：新会话 / 上下文丢失时，让 AI 用 3 分钟恢复对项目的认知。
> 最后核对：2026-11-23，HEAD = `5323442 docs(readme): My Space 统计项改为金羽毛`
> 维护方式：结构或主线发生变化时更新本文件；日常琐碎改动不必写。

---

## 1. 一句话定位

《蔚蓝》(Celeste) 主题的 **AI 日记伴侣 + 博客站**：用户写日记，AI 角色 Madeline 陪写、聊天；再扩展出 Badeline（梦境/镜面）、Oshiro（商店）、五人圆桌辩论、实时聊天室、BerryOS 桌面、PPT 播放器、电话亭唱歌等一整套氛围化页面。

- 非官方同人作品，非商业，美术/音乐/字体版权归 Extremely OK Games；被人要求下架需立即处理。
- 仓库：`melinhades/blog`，分支 `master`，Conventional Commits 风格提交。

## 2. 技术栈与运行形态

| 部分 | 技术 | 端口 |
|---|---|---|
| `blog-api`（核心 API） | Java 17 + Spring Boot 3.2.6 + MyBatis-Plus 3.5.11 | **8888** |
| `blog-admin`（后台） | Spring Boot + Spring Security（表单登录 + RBAC） | **8889** |
| `blog-ui`（前端） | 原生 HTML/CSS/JS + 全局版 Vue3，**无构建**，静态直开 | 任意静态服务 |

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
├── docs/                        设计/审计/研究文档（celeste-*.md 等，数量多）
├── specs/, .trae/specs/         规格与任务拆解（按特性命名）
└── README.src.md → README.md    长文 README（src 是源，构建出 md）
```

## 4. 前端约定（最容易踩坑的地方）

- **无构建**：改完刷新即可。`index.html` 等通过 `<script src="js/x.js?v=YYYYMMDDx">` 指纹破缓存；**改 JS 必须同步改 `?v=`**，否则线上/本地看到旧代码（`js/api.js`、`js/seed.js` 的指纹是大坑）。
- 大页面按功能拆多个 JS：`diary-1.js` / `diary-2.js`、`index-1.js` / `index-2.js`、`roundtable-1..3.js` 等；同名 `diary.js` 也存在，改之前先确认页面到底引了哪个。
- `js/api.js` 是唯一请求入口：`api(path, method, body, timeoutMs)`，自动带 `Authorization`=localStorage `token`；BASE_URL 逻辑为 localhost/127.0.0.1 → `http://localhost:8888`，否则 → `https://api.instapix.icu`。
- 页面 ↔ 主脚本：

| 页面 | 主要脚本 |
|---|---|
| `index.html` 首页 | `index-1/2.js`、`index-bird.js`、`seed.js` |
| `diary.html` 日记本 | `diary-1/2.js`、`write-madeline.js`、`feather-game.js`、`badeline-panel.js` |
| `shelf.html` 书架/梦境/心之门 | `shelf.js`、`celeste-mirror*.js`、`badeline-crawlout.js`、`dream-birds.js` |
| `write.html` 写作 | `write-1/2/3.js`、`celeste-hair.js`、`bird-motion.js` |
| `shop.html` Oshiro 旅馆 | `shop.js` |
| `me.html` 个人空间 | `me.js` |
| `roundtable.html` AI 圆桌 | `roundtable-1..3.js` + scenes/portraits/sfx/voice |
| `celeste-farewell-remembered-demo.html` 聊天室（当前入口） | `messages.js` |
| `berryos.html` 桌面 + PPT 播放 | `pptgen.js`、`cassette*.js` |
| `payphone.html` / `sing-v5.html` 唱歌 | `payphone.js`、`sing-v5.js`、`melody.js` |

- 全局字体：**Renogare + CelesteZH**；只有 `#gameDialogName` 用 Press Start 2P。
- 素材路径陷阱：`celeste-sounds/madeline/...` 中间有 `madeline/` 一层。
- GIF 像素小人**不要用 canvas 扫描自动定尺寸**（每帧透明边不同会抖动），写死像素值（Madeline 现为 56px）。

## 5. 后端路由表（根路径）

`agent`（Madeline 工具调用 SSE）、`articles`、`categorys`、`chat`、`comments`、`diary`、`feather`、`images`、`likes`、`login`/`logout`/`register`、`memory`、`notifications`、`persona`、`ppt`、`proactive`、`realtime-chat`（SSE 真人聊天）、`roundtable`（SSE 多角色辩论）、`tags`、`upload`、`users`、`test`。

`diary` 下关键端点：`companion`(+`/stream`)、`list/count/detail`、`daily-postcard`、`bubble`、`summary`、`snap-reflect`（月快照感言）、`emotion-analyze`、`oshiro-chat`、`heart-crystal`、`dream`、`dream-night-talk`、`badeline-chat`(+`/stream`)、`emotion-stats`、`emotion/update|current`。

## 6. AI 体系要点

- **AiClient**：OpenAI 兼容统一出口，主模型 / fast 模型（情绪抽取、意图分类等前处理）/ embedding 三套端点可分别配置。内置：全局最小间隔节流（`ai.min-interval-ms`）、429 指数退避（2s→4s→8s）、熔断（5 次失败开 30s）、仅 5xx/超时重试。
- **BYOK（用户自带 Key）**：`ms_sys_user.api_key / api_provider`，为空回落系统 Key；`api-key-setup-enhanced.html` 负责录入 + 探测。
- **PromptBuilder**：所有提示词集中地（chat、日记陪写、明信片、Oshiro、Badeline…）。改人设/口径先来这里。
- **Madeline Agent**（`service/ai/madeline/`）：工具调用循环 + SSE（step/emotion/delta），已接润色工具。
- **圆桌引擎**（`service/ai/roundtable/`）：Session CAS 起跑门、连接代际（防旧连接误杀新连接）、3 秒重连宽限回放、分块推送 + 前端按自然节奏打字、ConsensusTracker 提取共识/分歧。
- **情绪体系有两套，别混**：日记页 7 值（默认/可爱/不安/不开心/惊讶/怨恨/无语，非法回落默认）；Badeline 15 态（回复前缀 `[emotion:xxx]` 驱动立绘 + 语音）。
- **RAG**：`MemoryServiceImpl.searchContext()` → `ContextChunk{source,text,label,relevanceScore}`；打分含相似度阈值 0.3、时间衰减 τ=30 天、分源配额 memory/diary/lore = 0.4/0.4/0.2。
- **向量存储（双实现，可切）**：接口 `service/vector/VectorStore`。
  - `MysqlVectorStore`（默认）：TEXT 列存 JSON 向量 + 进程内 10 分钟缓存 + 全量余弦。
  - `MilvusVectorStore`：HNSW + COSINE，按 `user_id` 标量过滤做 ANN → 按主键回 MySQL 回表 → 同一份 `RetrievalScorer` 精排；异常熔断 60s 自动降级 MySQL；启动异步回填存量向量。
  - 开关 `rag.vector.store=mysql|milvus`（默认 mysql，零外部依赖）。Milvus 起法：`docker compose -f docker-compose.milvus.yml up -d`。
  - **坑**：`milvus-sdk-java` 传递依赖带进 `jackson-dataformat-xml`，会让 Spring MVC 把所有接口的响应变成 XML，pom 里已排除，别去掉。

## 7. 配置与密钥（不要写进文档、不要提交）

- `spring.profiles.active=dev`（`application.properties` 里写死），本机可加 `,local` 激活 `blog-api/config/application-local.properties`。
- 真实 Key 所在（**均被 .gitignore 忽略**）：`application-dev.properties`（SiliconFlow）、`blog-api/config/application-local.properties`（GLM 主对话 + 图片）。
- 生产靠环境变量：`JWT_SECRET`、`MYSQL_*`、`R2_*`、`AI_*`；`application-prod.yml` 里禁止写 `spring.profiles.active`（会抛 `InvalidConfigDataPropertyException`）。
- `SchemaInitializer` 启动时幂等补列，新增字段建议同时在 `resources/sql/` 放迁移脚本。

## 8. 质量门

- `mvn verify` 即全量校验：编译 + 单测 + **Checkstyle**（`checkstyle.xml`，verify 阶段 failOnViolation）+ **SpotBugs**（Medium 阈值，`spotbugs-excludes.xml`）。
- 测试：`blog-api/src/test` 下 24 个测试类，覆盖鉴权链、圆桌引擎、情绪管线、RAG 打分、架构约束（`ArchitectureTest`）；`RoundtableEngineE2eTest` 依赖外部 AI，CI 排除。
- CI：`.github/workflows/ci.yml`（JDK17 + `mvn clean verify -B`）、`qodana_code_quality.yml`（Qodana 基线扫描）。

## 9. 当前进行中的改动（截至 2026-11-23，未提交）

主线：**用户自定义 AI 端点（OpenAI 兼容）+ BYOK 体验升级**

- `SysUser` 新增 `apiBaseUrl` / `apiModel`；对应迁移 `sql/migration-sysuser-add-ai-endpoint.sql`（未跟踪）。
- `AiClient` +145 行：`sanitizeBaseUrl()`、`isPrivateHost()` **默认拒绝本机/内网地址防 SSRF**（`ai.allow-private-base-url=true` 可放开）、`probeKey` / `probeModels` / `listModels` / `testKeyModel`。
- `SysUserServiceImpl`、`UserController`、`ChatParam` 配套改造；`ChatServiceImpl` +57 行。
- `api-key-setup-enhanced.html` 改造为可选择端点 + 拉模型列表；其余 16 个 html 只是同步 `?v=` 资源指纹。
- 另一条：`.trae/specs/fix-security-and-redis-failopen/spec.md` 有 1 行改动（Redis fail-open 相关）。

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

# 前端（无构建，任选其一）
cd blog-ui && npx serve . -l 8080
python -m http.server 8080

# 数据库
mysql -uroot -p1234 blog < blog_backup.sql
```

## 12. 文档索引（已存在，别重复造）

| 文件 | 内容 |
|---|---|
| `README.src.md` / `README.md` | 全景说明、架构图、功能详解、部署（src 是源） |
| `blog-ui/AI交接文档.md` | 2026-08-30 前端交接（**已部分过时**，仅作历史） |
| `TROUBLESHOOTING.md` / `CONTRIBUTING.md` | 排障与贡献规范 |
| `docs/celeste-*.md` | 各场景移植/反编译/粒子/镜面等实现研究 |
| `docs/*audit*.md`、`docs/dream-system-review.md` | 代码/提示词审计报告 |
| `specs/celeste-character-engine/` | 角色引擎规格 + 任务拆解 |

> 冲突时以**代码实际状态**为准，文档只作线索。
