# Celeste 项目 CI/CD 说明（面试用）

> 基于仓库真实文件整理：`.github/workflows/ci.yml`、`.github/workflows/qodana_code_quality.yml`、
> `Dockerfile`、`pom.xml`、`cloudflare-keepalive/`。
> 更新于 2026-11-30。

---

## 0. 一句话说清结构

> **CI 在仓库里（GitHub Actions），CD 不在仓库里（靠托管平台的 Git 集成）。**

很多人以为"没有 deploy job 就不算 CI"，这是个误解。你这个项目的真实情况是：

| 环节 | 在哪 | 谁触发 |
|---|---|---|
| 编译 + 单测 + 静态检查 | GitHub Actions `ci.yml` | push / PR |
| 代码质量扫描 | GitHub Actions `qodana` | push / PR |
| 后端构建与部署 | Render（平台侧） | 监听 master push，用根目录 `Dockerfile` 重建 |
| 前端发布 | Cloudflare Pages（平台侧） | 监听 push，直接发布 `blog-ui` 静态文件 |
| 保活 | Cloudflare Worker | cron 每 5 分钟 |

**这个结构本身就是个可以讲的设计取舍**，不是偷懒 —— 后面第 4 节有应答话术。

---

## 1. CI 部分（仓库里能看到的）

### 1.1 `ci.yml` —— 唯一的质量门禁

**触发条件（三种）**

```yaml
on:
  push:
    branches: [master, main, "upgrade/**"]   # 主分支 + 升级分支
  pull_request:                              # 所有 PR
  workflow_dispatch:                         # 手动触发
```

> 注意：仓库当前默认分支是 `master`，但配置同时兼容 `main`，升级分支用 `upgrade/**` 通配。

**环境**

```yaml
- uses: actions/setup-java@v4
  with:
    distribution: temurin
    java-version: "17"
    cache: maven            # 缓存 ~/.m2，依赖不重复下载
```

**核心只有一条命令**

```bash
mvn -B clean verify \
    "-Dtest=!RoundtableEngineE2eTest" \
    "-Dsurefire.failIfNoSpecifiedTests=false"
```

**这一条命令实际卡了四件事**，因为它们绑定在 Maven 生命周期的不同阶段：

| 阶段 | 插件 | 做什么 | 失败后果 |
|---|---|---|---|
| `compile` | maven-compiler | 编译 | 直接中断 |
| `test` | maven-surefire | 跑单元/集成测试 | 中断 |
| `verify` | maven-checkstyle-plugin | 代码规范、坏味道 | 中断（`failOnViolation=true`） |
| `verify` | spotbugs-maven-plugin | 字节码级 bug 模式 | 中断（`failOnError=true`） |

所以 `verify` 是把整条生命周期跑到最后一个阶段 —— **这就是"一条命令卡四道门"的原理**，不是四次独立运行。

**两个参数必须能解释（面试会追）**

1. `-Dtest=!RoundtableEngineE2eTest`
   这个 E2E 依赖真实 AI 服务（外部网络 + 密钥 + 配额），放进 CI 必然 flaky。
   **这是有意识的隔离，不是漏配。** 可以说："我宁可它不在 CI 跑，也不要它每天红一次让人习惯性忽略。"

2. `-Dsurefire.failIfNoSpecifiedTests=false`
   `blog-admin` 模块没有测试类，`-Dtest` 过滤后 surefire 会因"没匹配到任何测试"报错。
   这个参数让它跳过而不是失败。**这是个踩过的坑，不是抄来的配置。**

### 1.2 `qodana_code_quality.yml` —— 第二道静态检查

```yaml
on:
  workflow_dispatch:
  pull_request:
  push:
    branches: [main]        # 注意：这里只监听 main，实际默认分支是 master
```

**关键配置**

| 配置 | 值 | 含义 |
|---|---|---|
| `pr-mode` | `false` | 分析**全量**代码，不是只看 diff |
| `use-caches` | `true` | 复用依赖缓存，加快扫描 |
| `post-pr-comment` | `true` | 结果直接评论在 PR 里 |
| `use-annotations` | `true` | 问题标在代码行上 |
| `push-fixes` | `none` | 不自动推修复（避免污染提交历史） |

**Qodana 和 Checkstyle/SpotBugs 的区别**（这是加分点）：

- Checkstyle / SpotBugs 在**本地 `mvn verify` 就能跑**，是门禁的一部分，快
- Qodana 是 JetBrains 的深度分析（数据流、重复代码、可空性），**只在 CI 跑**，慢但更全面
- 两者不重复：前者"必须过"，后者"提供改进建议"

> ⚠️ 一个可以主动说的不一致：`qodana` 只监听 `main`，而默认分支是 `master`，
> 所以目前它主要靠 `pull_request` 触发。**这是配置瑕疵，说比被问出来好。**

---

## 2. CD 部分（仓库外的三条线 + 一个保活）

### 2.1 后端 → Render（Docker）

Render 监听 GitHub push，拉代码后用**根目录 `Dockerfile`** 构建镜像并替换实例。

`Dockerfile` 是**两阶段构建**，三个设计点都值得讲：

**① 分层缓存优化**

```dockerfile
COPY pom.xml .
COPY blog-api/pom.xml blog-api/
COPY blog-admin/pom.xml blog-admin/
RUN mvn -B -q dependency:go-offline     # 依赖层独立

COPY blog-api/src blog-api/src          # 源码层在后
COPY blog-admin/src blog-admin/src
RUN mvn -B clean package -DskipTests
```

> 关键：**先拷 pom 跑依赖下载，再拷源码**。
> 因为 Docker 层是按指令顺序缓存的 —— 只改代码时 pom 层命中，依赖不重下载。
> 反过来写（先 COPY . 再 mvn package），每次改一行代码都要重新拉全部依赖。

**② 运行镜像最小化**

```dockerfile
FROM eclipse-temurin:17-jre-alpine
```

构建阶段用 `maven:3.9-eclipse-temurin-17`（有 Maven 和 JDK），运行阶段只要 JRE + Alpine。
**产物镜像里不带 Maven、不带源码、不带完整 JDK。**

**③ 免费额度的真实约束**

```dockerfile
ENV JAVA_OPTS="-Xms128m -Xmx256m -XX:MaxRAMPercentage=70"
ENV SPRING_PROFILES_ACTIVE=prod
ENV TZ=Asia/Shanghai
```

- `-Xmx256m`：Render 免费实例只有 512MB，不限制必然 OOM 崩溃
- `SPRING_PROFILES_ACTIVE=prod`：`application-dev.properties` 被 `.gitignore` 挡住，云端没有这个文件，不强制 prod 会启动失败
- `TZ`：日志时间戳和定时任务要对

> 这三条都是"在 512MB 免费额度上跑 Spring Boot 3"才有的问题。**能讲出来说明你真部署过。**

### 2.2 前端 → Cloudflare Pages

`blog-ui/` 是**纯静态目录，没有构建步骤**：

- Cloudflare Pages 监听 push，直接把 `blog-ui` 当产物目录发布
- `blog-ui/_headers` 控制响应头（缓存策略、安全头）
- 所以前端**没有 CI 校验** —— 改了 HTML 直接上线，过不了任何检查

**这是明确的缺口，主动说**（见第 5 节）。

### 2.3 数据层

| 组件 | 用的是 | 说明 |
|---|---|---|
| 数据库 | TiDB Cloud（Starter Free） | MySQL 协议兼容，所以 `mysql-connector-j` 能直连 |
| 缓存 | Upstash Redis | 免费额度 |
| 图片存储 | Cloudflare R2（S3 兼容） | `r2.enabled=false` 时回落到数据库存 blob |

### 2.4 保活 → Cloudflare Worker

`cloudflare-keepalive/worker.js`：

```js
const TARGET = "https://api.instapix.icu/actuator/health";

export default {
  async scheduled(event, env, ctx) {   // cron 触发
    ctx.waitUntil(ping());
  },
  async fetch() {                       // 手动访问也能触发一次
    return new Response(await ping());
  },
};
```

`wrangler.jsonc`：

```jsonc
"triggers": { "crons": ["*/5 * * * *"] }
```

**为什么需要它**：Render 免费实例 **15 分钟无访问就休眠**，下一个访客会撞上冷启动（503 或 30 秒以上延迟）。
这个 Worker 每 5 分钟请求一次 `/actuator/health`，把实例压住不休眠。

> 这是个很典型的"用免费额度就得自己补运维"的例子。
> 而且它依赖 `spring-boot-starter-actuator` 暴露的 `/actuator/health` —— **监控端点和保活是同一个东西**。

---

## 3. 日常怎么用

### 3.1 本地跑同一条门禁（最重要的一条习惯）

```bash
mvn -B clean verify "-Dtest=!RoundtableEngineE2eTest" "-Dsurefire.failIfNoSpecifiedTests=false"
```

**这条必须和 `ci.yml` 里一字不差。**
意义在于：本地绿了，CI 基本就绿。如果本地跑的是 `mvn test`，CI 跑的是 `mvn verify`，就会出现"本地过、CI 挂"——绝大多数是 Checkstyle 或 SpotBugs 挂的，而不是测试挂的。

> 面试可以直接说：「我本地门禁和 CI 用的是同一条命令，就是为了消灭'本地能过 CI 挂'这类假问题。」

### 3.2 想只跑测试不想跑静态检查

```bash
mvn test -Dtest=ArticleServiceImplPublishTimeTest     # 单个类
mvn test -Dtest="*ServiceImplTest"                     # 按模式
mvn test -Dgroups=...                                  # 如果有打 tag
```

### 3.3 看结果

- GitHub → Actions 标签页 → 选具体 run → `verify` job 日志
- Checkstyle 违规会以 `[ERROR] xxx.java:12: ...` 打在日志里
- SpotBugs 违规会给出 bug 类型（如 `NP_NULL_ON_SOME_PATH`）和 `spotbugs-excludes.xml` 是否豁免
- Qodana 的结果直接评论在 PR 里，或看 SARIF 报告

### 3.4 怎么发版

```
git push origin master  →  GitHub Actions 跑 CI（不等它也照样部署）
                        →  Render 检测到 push，重建镜像，滚动替换
                        →  Cloudflare Pages 检测到 push，发布 blog-ui
```

**注意一个真实风险**：Render 和 Cloudflare Pages 是**独立监听 push 的**，不等 CI 结果。
所以**CI 红了，线上照样会更新**。

### 3.5 怎么回滚

- **后端**：Render 控制台 → Deploys → 选上一个成功版本 → Redeploy。这是最快的。
- **前端**：Cloudflare Pages → Deployments → 选历史版本 → Rollback。
- **代码层**：`git revert` 后 push，让流水线重新走一遍（慢但是干净的）。

> 面试如果问"怎么回滚"，答平台侧一键回滚 + 说明为什么不走 tag：因为项目是单人维护，tag 流程的成本大于收益。

### 3.6 加一项新检查怎么加

| 想加什么 | 改哪 |
|---|---|
| 新的静态检查（如 PMD） | 父 `pom.xml` 的 `<plugins>`，绑定 `verify` 阶段 |
| 测试覆盖率 | 父 pom 加 `jacoco-maven-plugin`，`prepare-agent` + `report` |
| 依赖漏洞扫描 | 加一个 workflow 跑 `mvn dependency-check:check` 或开 Dependabot |
| 前端校验 | 加一个 job 跑 HTML/link 校验 |
| 部署前强制等 CI | Render 设置里开 "Auto-Deploy: After CI Checks Pass"（如果有该选项）或改用手动 Deploy Hook |

---

## 4. 面试怎么讲

### 30 秒版（背这段）

> 这个项目的 CI 在 GitHub Actions，CD 靠托管平台的 Git 集成。
>
> CI 只有一条命令：`mvn clean verify`，但它同时卡住四件事——编译、单测、Checkstyle、SpotBugs，因为后两个插件都绑在 verify 阶段。另外有一个 Qodana 工作流做深度静态分析，结果直接评论在 PR 上。
>
> CD 不在仓库里：push 到 master 后，Render 用两阶段 Dockerfile 重建后端镜像，Cloudflare Pages 发布前端静态目录。Dockerfile 里做了依赖层缓存、运行镜像换成 Alpine JRE、JVM 内存限制到 256M，因为免费额度只有 512MB。
>
> 还有一个 Cloudflare Worker 每 5 分钟 ping 一次 `/actuator/health`，防止 Render 免费实例休眠。

### 高频追问 & 应答

**Q1：为什么没有 deploy job？**
> 「因为部署目标是托管平台，它们自带 GitHub 集成，我写 deploy job 等于重新实现平台能力，还要自己管 API key 和回滚。
> 代价是**部署过程不透明** —— 看不到一条完整流水线，也没法在部署前插一道人工确认。如果哪天要加灰度发布，就必须把部署收回到 Actions 里。」

**Q2：一条 `mvn clean verify` 怎么卡四件事？**
> 「不是四次运行，是一次运行跑完整条 Maven 生命周期。surefire 在 test 阶段，Checkstyle 和 SpotBugs 的 execution 都绑在 verify 阶段，`clean` 保证不用旧产物。所以 verify 是最后一关，前面任何一环挂了都到不了它。」

**Q3：为什么排除 E2E？**
> 「它依赖真实 AI 服务，需要密钥和配额，网络一抖就红。放进 CI 会变成 flaky 用例，而 flaky 用例最坏的结果不是误报，是让人开始习惯性忽略红灯。所以我明确排除它，本地需要时手动跑。」

**Q4：Dockerfile 为什么分两阶段？**
> 「构建阶段要 Maven 和 JDK，运行阶段只需要 JRE。分两阶段后，最终镜像里不含 Maven、源码和构建缓存，体积小很多，攻击面也小。」

**Q5：为什么先 COPY pom 再 COPY src？**
> 「利用 Docker 的层缓存。依赖下载单独一层，只改代码时这层命中，不用重新拉依赖。如果先 `COPY .` 再 `mvn package`，改一行代码就要重下全部依赖，构建时间从 1 分钟变 5 分钟。」

**Q6：免费实例休眠怎么解决的？**
> 「Render 免费版 15 分钟没访问就休眠，下一个访客撞冷启动。我写了个 Cloudflare Worker，cron 每 5 分钟请求一次 `/actuator/health`。这个端点本来就是 actuator 提供的健康检查，等于复用监控端点做保活。」

**Q7：CI 红了会拦住上线吗？**
> 「不会。Render 和 Cloudflare Pages 是独立监听 push 的，不等 CI 结果。
> **这是这套方案最大的风险**，也是我最想改的地方——要么在平台里配"CI 通过后再部署"，要么把部署收回 Actions。」

**Q8：如果让你补，先补什么？**
> 「三件，按优先级：
> ① **Jacoco 覆盖率** —— 现在我说不出任何覆盖率数字，这是最尴尬的地方，加个插件就有。
> ② **部署前等 CI** —— 现在 CI 红了照样上线，这是真实风险。
> ③ **依赖漏洞扫描** —— 项目依赖不少（Spring Boot 3.2.6、MyBatis-Plus、AWS SDK），没有 CVE 检查。」

---

## 5. 主动交代缺口（诚实即加分）

测开面试里，"你知道自己没做什么"比"你做了什么"更能体现水平。这五条主动说：

| 缺口 | 怎么说 |
|---|---|
| **CI 不卡部署** | "Render 和 CF Pages 独立监听 push，CI 红了照样上线。这是当前最大的风险点。" |
| **前端零 CI** | "`blog-ui` 是静态目录，没有构建也没有校验，改了直接发。想加的话至少要跑 HTML 校验和死链检查。" |
| **无覆盖率数字** | "没接 Jacoco，所以报不出覆盖率。这是明确缺口，加插件就能出。" |
| **无依赖漏洞扫描** | "没开 Dependabot，也没跑 OWASP dependency-check。" |
| **E2E 不进流水线** | "E2E 只本地手动跑，所以线上没有端到端验证。" |
| **`qodana` 监听 main 但默认分支是 master** | "配置瑕疵，实际主要靠 PR 触发。" |

---

## 6. 事实校正（重要，避免被追问打穿）

`docs/测试体系.md` 里写的是"24 个测试类"，**实际数量已变**：

```
blog-api/src/test  共 29 个 .java 文件
  ├─ 28 个 *Test.java（测试类）
  └─  1 个 InMemoryMilvusGateway.java（测试替身，不是测试类）
blog-admin/src/test  0 个（无测试）
```

**面试说 28 个测试类 + 1 个测试替身**，别说 24，也别把测试替身算成测试类。

`@Disabled` 的用例在 `RAGEvalTest` 里（语义泛化场景，需要真实 embedding 服务）。

另外注意：`docs/测试体系.md` 第 1 节表格里提到"CI 门禁 → `mvn clean verify`"，这个描述是准确的。
