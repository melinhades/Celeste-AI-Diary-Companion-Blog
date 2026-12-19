# docs/ 文档导航

> 这个目录有 40 多份文档，跨了研究、审计、设计、评测、部署五类，早期没有分组。
> 本页是**唯一入口**：先按用途找文档，别从文件名猜。
> 维护规则见文末；仓库整体结构看 [`PROJECT_CONTEXT.md`](PROJECT_CONTEXT.md)。

---

## 0. 先读哪个

| 你想做的事 | 读这个 |
|---|---|
| 新会话或上下文重置 | [项目记忆](PROJECT_CONTEXT.md) —— 快速恢复、任务入口、前后端调用链、验证命令 |
| 规划后续开发 | [长期路线图与任务交接](LONG_TERM_ROADMAP.md) · [首轮评估与四周计划](ITERATION_PLAN_20261217.md) |
| 查找素材、预览动画、反查页面引用 | [Atlas Explorer 本地素材浏览器](../tools/atlas/README.md) |
| 了解项目全貌、功能、部署 | [仓库根 README](../README.md) |
| 参与开发 / 提交前检查 | [CONTRIBUTING.md](../CONTRIBUTING.md) |
| 部署或排障 | [`CICD说明.md`](CICD说明.md)、[`milvus-deploy.md`](milvus-deploy.md)、[TROUBLESHOOTING.md](../TROUBLESHOOTING.md) |

---

## 1. 架构与运行

| 文件 | 用途 | 状态 |
|---|---|---|
| [`断流续读.md`](断流续读.md) | SSE 断流补帧、回放缓冲、Redis 镜像的设计 | 当前 |
| [`分块与检索.md`](分块与检索.md) | RAG 分块、候选窗口、打分口径 | 当前 |
| [`spring-boot-3.2.6-upgrade.md`](spring-boot-3.2.6-upgrade.md) | 框架升级记录与踩坑 | 历史 |
| [`CICD说明.md`](CICD说明.md) | GitHub Actions 与本地门禁的一致性 | 当前 |
| [`milvus-deploy.md`](milvus-deploy.md) | Milvus / Zilliz 本地与云端起法、降级回 MySQL | 当前 |

## 2. AI、提示词与评测

| 文件 | 用途 | 状态 |
|---|---|---|
| [`diary-prompts.md`](diary-prompts.md) | 提示词总表与逐字原文 | 当前 |
| [`prompt-rewrite-package.md`](prompt-rewrite-package.md) | 提示词按发送顺序分块的整理包 | 当前 |
| [`prompt评测.md`](prompt评测.md) | 评测协议、噪声底、逐例差分与判定口径 | 当前 |
| [`EVAL_RESULTS.md`](EVAL_RESULTS.md) | 已有评测数字，以及**还没有的数字** | 当前 |
| [`agent协议版本.md`](agent协议版本.md) | Agent 工具调用协议的版本演进 | 当前 |
| [`agent迭代路线.md`](agent迭代路线.md) | Agent 能力路线与工具清单 | 历史 |
| [`agent-loop刹车.md`](agent-loop刹车.md) | 工具调用循环怎么收敛、怎么防跑飞 | 当前 |
| [`上下文预算.md`](上下文预算.md) | 上下文预算分配结论 | 当前 |
| [`上下文裁剪实验.md`](上下文裁剪实验.md) | 裁剪实验的数据与对照 | 历史（实验记录） |

## 3. 测试、审计与复盘

| 文件 | 用途 | 状态 |
|---|---|---|
| [`comment-audit.md`](comment-audit.md) | 评论链路审计 | 历史 |
| [`dead-code-audit.md`](dead-code-audit.md) | 死代码审计 | 历史 |
| [`dream-system-review.md`](dream-system-review.md) | 梦境系统实现根因审查 | 历史 |
| [`ppt-trigger-diagnosis.md`](ppt-trigger-diagnosis.md) | PPT 触发链路问题定位 | 历史 |
| [`badeline-diary-mode-plan.md`](badeline-diary-mode-plan.md) | Badeline 日记模式方案 | 历史 |
| [`badeline-madeline-copresence-plan.md`](badeline-madeline-copresence-plan.md) | 双角色同屏方案 | 历史 |
| [`wavedash-ppt-design.md`](wavedash-ppt-design.md) | wavedash 演示稿设计 | 历史 |

> 标注「历史」的是当时的决策记录，**不作为当前实现依据**；当前行为以 `PROJECT_CONTEXT.md` 和代码为准。

## 4. Celeste 逆向与前端专项研究

这一组是本项目最有分量、也最容易被埋没的材料：把《蔚蓝》的角色动作、过场、粒子、镜面等逐项反编译并复刻成浏览器 demo。

| 文件 | 用途 |
|---|---|
| [`celeste-dash-article.md`](celeste-dash-article.md) | 冲刺状态机逆向长文（可发布正文），区分源码级事实 / IL 级事实 / 推断 / 近似 |
| [`celeste-dash-promo.md`](celeste-dash-promo.md) | 长文的分平台推广文案、UTM、发布节奏（草稿，未发布） |
| [`celeste-dash-first-wave-report.md`](celeste-dash-first-wave-report.md) | 第一波发布结果：**未发布**，记录卡点与权限边界 |
| [`celeste-bird-motion.md`](celeste-bird-motion.md) | 鸟的运动与视差 |
| [`celeste-bubble-rea.md`](celeste-bubble-rea.md) | 气泡效果复刻 |
| [`celeste-death-rea.md`](celeste-death-rea.md) | 死亡效果复刻 |
| [`celeste-feather-glider-rea.md`](celeste-feather-glider-rea.md) | 金羽毛 / 滑翔体 |
| [`celeste-shelf-mirror-rea.md`](celeste-shelf-mirror-rea.md) | 书架镜面 |
| [`celeste-shop-cutscene-rea.md`](celeste-shop-cutscene-rea.md) | 旅馆过场 |
| [`badeline-appear-rea.md`](badeline-appear-rea.md) | Badeline 出场 |

> 另有根目录的 `celeste-dash-反编译研究.md`（约 197 KB），是上述长文的**研究底稿**，被规格文档与长文交叉引用，因此保留在根目录不移动。

## 5. 生成物与静态资源

| 文件 | 说明 |
|---|---|
| [`LICENSE.src.md`](LICENSE.src.md) → [`LICENSE.md`](LICENSE.md) | 字体内嵌版许可证；**改 src，用 `tools/build_readme_fonts.py` 生成 md** |
| [`banner.jpg`](banner.jpg) | 文档用横幅 |
| [`screenshots/`](screenshots/) | 16 张页面截图，README 与分享页引用 |

根目录同样有生成对：`README.src.md → README.md`、`CONTRIBUTING.src.md → CONTRIBUTING.md`。**不要直接编辑 `.md` 产物**。

## 6. 本地存在、但不入库的文件

以下文件在 `.gitignore` 里，只在本机可用，**GitHub 上看不到**，不要在上面写指向它们的链接：

- 面试材料：话术表、口述稿、应答手册、自我介绍、测试体系、决策复盘、story 稿
- 本地运营文档：项目推流执行包

## 7. 维护约定

1. **新文档先归类**：属于上面哪一节就放进哪一节；不属于任何一节，先想清楚是不是该单独建文件。
2. **新增后更新本页**，并跑 `python tools/check-repo-layout.py --check`（会校验本页所有链接真实存在）。
3. **历史文档不删**，但必须标「历史」，避免有人拿旧结论当现状。
4. **根目录不再新增散落文件**：契约白名单见 `tools/check-repo-layout.py`，新文件请放到 `docs/`、`tools/`、对应模块或 `blog-ui/`。
5. **脚本统一放 `tools/`**（构建、字体、指纹、评测差分、布局检查），不再使用 `scripts/`。
