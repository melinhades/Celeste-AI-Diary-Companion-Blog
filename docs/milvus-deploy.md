# RAG 切到 Milvus：部署与验证

对应配置开关：`rag.vector.store=${RAG_VECTOR_STORE:mysql}`。
代码侧无需改动——`VectorStoreConfig` 只负责装配，业务层注入的是 `VectorStore` 接口。

## 为什么切

`MysqlVectorStore` 每轮对话要从库里拉回整条实体（含 1024 维向量的 JSON 文本）：

| 集合 | 召回窗口 | 单条约 9.2 KB | 合计 |
|---|---|---|---|
| memory | 200 行 | | 1.8 MB |
| diary | 300 行 | | 2.7 MB |
| lore | 500 行 | | 4.5 MB |

线上库是满窗口 + 跨区传输（Render ↔ TiDB Cloud），**每轮约 9 MB**。本地库只有几十条，所以「本地快、线上慢」。

切到 Milvus 后：ANN 只返回主键 + 相似度，再按主键回表取这几十条的业务字段，传输量降到几十 KB。

## 方案 A：Zilliz Cloud（推荐，托管、免运维）

1. 注册后建一个 **Free / Serverless** 集群（1 GB 免费额度，按 1024 维 × 几千条算，够用很久）。
2. 选择与 Render 同区域的可用区（Render 默认 Oregon → AWS `us-west-2`），跨境 RTT 是每轮都要付的税。
3. 记下两样东西：
   - **Public Endpoint**，形如 `in03-xxxxxxxx.serverless.us-west-2.aws.cloud.zilliz.com`
   - **API Key**（集群页 → API Keys → 新建）
4. 连接参数对应关系：

| 环境变量 | 值 |
|---|---|
| `RAG_VECTOR_STORE` | `milvus` |
| `MILVUS_HOST` | `in03-xxxxxxxx...cloud.zilliz.com`（只填主机名，不带 `https://`） |
| `MILVUS_PORT` | `443` |
| `MILVUS_SECURE` | `true` |
| `MILVUS_TOKEN` | 上面拿到的 API Key |
| `MILVUS_DATABASE` | 留空（用 default） |

> **别用 `MILVUS_USERNAME=token` + `MILVUS_PASSWORD=<key>` 的组合。**
> Zilliz 文档是这么写的，但 SDK 的 `withAuthorization` 会把两者拼成 `"token:<key>"` 再 base64，
> 而 Zilliz 只认裸 key，实测一律返回 `UNAUTHENTICATED: Token not found or unauthorized`。
> `SdkMilvusGateway` 已做兼容（username 写成 `token` 时自动改走 `withToken`），
> 但新配置请直接用 `MILVUS_TOKEN`，语义更清楚。

## 方案 B：自建（内网 / 轻量服务器）

仓库已有 `docker-compose.milvus.yml`。本机跑要注意两个坑：

- `minio/minio` 固定 tag 在多数国内镜像源被 403，用 `docker-compose.milvus.local.yml` 覆盖成 `minio:latest`；
- 若 `up` 曾因端口冲突失败，重跑 `up` 会复用没接入网络的旧容器（表现为 etcd DNS 解析失败、一直 unhealthy），
  必须 `up -d --force-recreate standalone`。

```bash
docker compose -f docker-compose.milvus.yml -f docker-compose.milvus.local.yml up -d
```

自建时 `MILVUS_SECURE=false`，`MILVUS_PORT=19530`，账号密码按集群实际配置（未开鉴权则留空）。

## 连不上时按错误码定位

Zilliz 的鉴权失败有好几种，错误码能直接区分是「key 错」还是「集群/权限错」，别靠猜：

| 返回 | 含义 | 处理 |
|---|---|---|
| `80001 Invalid token` | key 本身无效（截断、多空格、带了不该带的前缀） | REST 用 `Authorization: Bearer <原始key>`；SDK 用 `withAuthorization("token", key)` 或 `withToken(key)` |
| `80002 Token not found or unauthorized` | 被拼成了 `xxx:<key>` 形态，但 `xxx` 这个用户不存在 | 别手动加 `db_admin:` / `token:` 前缀，让 SDK 按官方组合来 |
| `90102 The cluster does not exist in region xxx` | 集群 ID 或区域写错（endpoint 里 `in03-xxxxxxxx` 那段） | 回控制台复制 Public Endpoint |
| `80020 Cluster not exist or you don't have permission` | **key 有效，但它看不到这个集群** | 见下方自查 |

`80020` 是最容易误判的一种——它不是 key 写错。用控制面接口自查这把 key 到底能看到哪些集群：

```bash
curl -s "https://api.cloud.zilliz.com/v2/clusters" -H "Authorization: Bearer <API_KEY>"
# {"code":0,"data":{"count":0,...,"clusters":[]}}  ← key 有效，但所属项目下没有任何集群
```

`code:0` 说明 key 通过鉴权；`clusters` 为空说明这把 key 所属的 project 里没有集群，
自然访问不到另一个 project 的集群——去**集群所在的那个 project** 里重新生成 API Key，
或用该集群的 Cluster User（用户名 + 密码）当 `MILVUS_USERNAME` / `MILVUS_PASSWORD`。

排查顺序建议：先用 REST（`POST /v2/vectordb/collections/list`）确认 key 与集群能对上，
再改 Java 配置——REST 通不过时，SDK 一定也通不过，改代码是白改。

## 对托管集群跑集成测试

`MilvusGatewayIntegrationTest` 的端点全部走环境变量，本地与托管集群共用同一套 7 个用例：

```bash
MILVUS_IT=true \
MILVUS_IT_HOST=in03-xxx.serverless.aws-eu-central-1.cloud.zilliz.com \
MILVUS_IT_PORT=443 MILVUS_IT_SECURE=true \
MILVUS_IT_TOKEN=<api-key> \
mvn -pl blog-api test -Dtest=MilvusGatewayIntegrationTest
```

注意：用例会 drop 掉 `celeste_memory` / `celeste_diary` / `celeste_lore`，
**只能对空集群跑**，别指向有真实数据的实例。

## 首次启动会发生什么

`milvusBackfillRunner` 在启动后异步把 MySQL 里已有的 embedding 灌进 Milvus（幂等，主键固定），
不阻塞启动。日志关键字：

```
向量存储使用 Milvus: <host>:<port> tls=true
Milvus 集合就绪: celeste_memory dim=1024
Milvus 索引回填完成，写入 N 条向量
```

第一次回填的时间与历史数据量成正比（几百条约几秒，上万条要几分钟）。回填没跑完时，
检索会命中空结果并自动回落 MySQL（`MilvusVectorStore.search` 里 `recalled.isEmpty()` 分支），
所以**不会出现召回骤降为空**。

## 验证清单

1. 启动日志出现上面三行，且 `tls` 与配置一致；
2. 调一次带 AI 的日记对话，看 blog-admin「AI 调用链」的 `retrieval` 段耗时——应从数百 ms 降到几十 ms；
3. 观察几轮后 `memory` 的召回是否正常（不能出现「新记忆搜得到、老记忆搜不到」，那就是回填没跑完）；
4. 故意把 `MILVUS_PORT` 改错重启一次，确认日志打印「Milvus 不可达…自动降级为 MySQL」且功能仍可用。

## 回滚

把 `RAG_VECTOR_STORE` 改回 `mysql` 并重启即可，不需要迁移数据——MySQL 一直是权威存储，
Milvus 只是索引副本（写入走 `MilvusVectorStore.upsert`：先落 MySQL，再写索引）。

## 注意

- **维度不可变**：集合按 embedding 维度建，换 embedding 模型（如 bge-m3 1024 维 → 其他维度）必须先 drop 集合再回填。
  `SdkMilvusGateway.ensureCollection` 会在维度不一致时直接抛异常并提示删集合，不会静默写坏。
- **集合是全局的**：`celeste_memory` / `celeste_diary` / `celeste_lore` 三个名字固定，同一集群不要给别的项目共用。
- 集成测试会 drop 这三个集合，**只能对空库或本地集群跑**。
