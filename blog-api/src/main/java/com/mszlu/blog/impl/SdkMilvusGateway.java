package com.mszlu.blog.impl;

import com.mszlu.blog.service.vector.MilvusGateway;
import com.mszlu.blog.service.vector.MilvusScoredId;
import com.mszlu.blog.service.vector.VectorCollection;
import com.mszlu.blog.service.vector.VectorRecord;
import io.milvus.client.MilvusServiceClient;
import io.milvus.common.clientenum.ConsistencyLevelEnum;
import io.milvus.grpc.DataType;
import io.milvus.grpc.DescribeCollectionResponse;
import io.milvus.grpc.KeyValuePair;
import io.milvus.grpc.SearchResults;
import io.milvus.param.ConnectParam;
import io.milvus.param.IndexType;
import io.milvus.param.MetricType;
import io.milvus.param.R;
import io.milvus.param.collection.CreateCollectionParam;
import io.milvus.param.collection.DescribeCollectionParam;
import io.milvus.param.collection.DropCollectionParam;
import io.milvus.param.collection.FieldType;
import io.milvus.param.collection.HasCollectionParam;
import io.milvus.param.collection.LoadCollectionParam;
import io.milvus.param.collection.ReleaseCollectionParam;
import io.milvus.param.dml.DeleteParam;
import io.milvus.param.dml.InsertParam;
import io.milvus.param.dml.SearchParam;
import io.milvus.param.dml.UpsertParam;
import io.milvus.param.index.CreateIndexParam;
import io.milvus.response.SearchResultsWrapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Milvus SDK 的真实实现。
 * <p>
 * 集合规划：一个 {@link VectorCollection} 对应一个 Milvus collection（celeste_memory / celeste_diary /
 * celeste_lore），用户维度用标量字段 user_id + 过滤表达式隔离——不用 partition 是因为这里的租户数
 * 可能上千，而 Milvus 的 partition 数量建议控制在百级以内。
 * <p>
 * 索引：HNSW + COSINE。选 HNSW 而不是 IVF_FLAT 的理由是数据量（单机百万级以下）下 HNSW 不需要
 * 训练、召回更稳；M 控制每个节点的邻居数、efConstruction 控制建图质量、检索时 ef 控制候选队列长度
 * （ef 越大越准越慢）。
 * <p>
 * 超时：连接与 RPC 都设 rag.milvus.timeout-ms，Milvus 挂掉时快速失败，交给上层降级，
 * 而不是让 HTTP 线程卡在 gRPC 上。
 */
@Slf4j
public final class SdkMilvusGateway implements MilvusGateway {

    private static final String ID_FIELD = "id";
    private static final String USER_FIELD = "user_id";
    private static final String REF_FIELD = "ref_id";
    private static final String DATE_FIELD = "create_date";
    private static final String VECTOR_FIELD = "embedding";

    /** VARCHAR 主键/外键的最大长度：雪花 ID 19 位，留足余量 */
    private static final int VARCHAR_MAX_LENGTH = 64;

    private final MilvusServiceClient client;
    private final MetricType metricType;
    private final String indexExtraParam;
    private final String searchExtraParam;

    /** 已确认存在且已 load 的集合，避免每次都 describe + load */
    private final Set<VectorCollection> ready = ConcurrentHashMap.newKeySet();

    /** 本地/自建 Milvus 走明文 gRPC（无 TLS），保留此签名方便测试与单机部署 */
    public SdkMilvusGateway(String host, int port, String database, String username, String password,
                            long timeoutMs, String metric, int hnswM, int hnswEfConstruction, int searchEf) {
        this(host, port, database, username, password, null, false,
                timeoutMs, metric, hnswM, hnswEfConstruction, searchEf);
    }

    /**
     * 无 token 版本，兼容自建 Milvus 的账号密码鉴权。
     *
     * @param secure 是否走 TLS。托管服务（Zilliz Cloud / Milvus 开启 TLS）必须为 true，
     *               否则握手阶段就会失败；自建单机默认 false 保持零配置可用。
     */
    public SdkMilvusGateway(String host, int port, String database, String username, String password,
                            boolean secure, long timeoutMs, String metric,
                            int hnswM, int hnswEfConstruction, int searchEf) {
        this(host, port, database, username, password, null, secure,
                timeoutMs, metric, hnswM, hnswEfConstruction, searchEf);
    }

    /**
     * @param token 托管服务的 API Key（Zilliz Cloud）。非空时优先走 token 鉴权。
     */
    public SdkMilvusGateway(String host, int port, String database, String username, String password,
                            String token, boolean secure, long timeoutMs, String metric,
                            int hnswM, int hnswEfConstruction, int searchEf) {
        ConnectParam.Builder connect = ConnectParam.newBuilder()
                .withHost(host)
                .withPort(port)
                .withSecure(secure)
                .withConnectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .withRpcDeadline(timeoutMs, TimeUnit.MILLISECONDS);
        if (StringUtils.hasText(database)) {
            connect.withDatabaseName(database);
        }
        if (StringUtils.hasText(token)) {
            connect.withToken(token);
        } else if (StringUtils.hasText(username) && StringUtils.hasText(password)) {
            if ("token".equalsIgnoreCase(username.trim())) {
                // Zilliz Cloud 的文档写的是 username=token + password=<API Key>，但 SDK 的
                // withAuthorization 会把它拼成 "token:<key>" 再 base64，而 Zilliz 只认裸 key——
                // 实测这种写法一律 UNAUTHENTICATED，必须换成 withToken。
                connect.withToken(password);
            } else {
                connect.withAuthorization(username, password);
            }
        }
        this.client = new MilvusServiceClient(connect.build());
        this.metricType = MetricType.valueOf(StringUtils.hasText(metric) ? metric : "COSINE");
        this.indexExtraParam = "{\"M\":" + hnswM + ",\"efConstruction\":" + hnswEfConstruction + "}";
        this.searchExtraParam = "{\"ef\":" + searchEf + "}";
        log.info("Milvus 客户端已初始化: {}:{}/{} tls={} metric={} index={}",
                host, port, StringUtils.hasText(database) ? database : "default",
                secure, this.metricType, indexExtraParam);
    }

    @Override
    public void ensureCollection(VectorCollection collection, int dimension) {
        if (ready.contains(collection)) {
            return;
        }
        synchronized (this) {
            if (ready.contains(collection)) {
                return;
            }
            String name = collectionName(collection);
            R<Boolean> exists = client.hasCollection(
                    HasCollectionParam.newBuilder().withCollectionName(name).build());
            check(exists, "hasCollection(" + name + ")");
            if (Boolean.TRUE.equals(exists.getData())) {
                int actual = existingDimension(name);
                if (actual > 0 && actual != dimension) {
                    // 换 embedding 模型后维度变了：Milvus 不允许原地改维度，必须删集合重建 + 回填
                    throw new IllegalStateException("Milvus 集合 " + name + " 维度为 " + actual
                            + "，与当前 embedding 维度 " + dimension + " 不一致，请删除该集合后重新回填索引");
                }
            } else {
                createCollection(name, dimension);
                createIndex(name);
            }
            R<?> loaded = client.loadCollection(
                    LoadCollectionParam.newBuilder().withCollectionName(name).build());
            check(loaded, "loadCollection(" + name + ")");
            ready.add(collection);
            log.info("Milvus 集合就绪: {} dim={}", name, dimension);
        }
    }

    private void createCollection(String name, int dimension) {
        CreateCollectionParam param = CreateCollectionParam.newBuilder()
                .withCollectionName(name)
                .withDescription("Celeste RAG vectors")
                .withShardsNum(2)
                .addFieldType(FieldType.newBuilder()
                        .withName(ID_FIELD).withDataType(DataType.VarChar)
                        .withMaxLength(VARCHAR_MAX_LENGTH).withPrimaryKey(true).withAutoID(false).build())
                .addFieldType(FieldType.newBuilder()
                        .withName(USER_FIELD).withDataType(DataType.VarChar)
                        .withMaxLength(VARCHAR_MAX_LENGTH).build())
                .addFieldType(FieldType.newBuilder()
                        .withName(REF_FIELD).withDataType(DataType.VarChar)
                        .withMaxLength(VARCHAR_MAX_LENGTH).build())
                .addFieldType(FieldType.newBuilder()
                        .withName(DATE_FIELD).withDataType(DataType.Int64).build())
                .addFieldType(FieldType.newBuilder()
                        .withName(VECTOR_FIELD).withDataType(DataType.FloatVector).withDimension(dimension).build())
                .build();
        check(client.createCollection(param), "createCollection(" + name + ")");
    }

    private void createIndex(String name) {
        CreateIndexParam hnsw = CreateIndexParam.newBuilder()
                .withCollectionName(name)
                .withFieldName(VECTOR_FIELD)
                .withIndexType(IndexType.HNSW)
                .withMetricType(metricType)
                .withExtraParam(indexExtraParam)
                .build();
        R<?> resp = client.createIndex(hnsw);
        if (resp != null && resp.getStatus() != null && resp.getStatus() == 0) {
            return;
        }
        // 托管服务（如 Zilliz Cloud Serverless）不一定允许显式指定 HNSW 和自定义 M / efConstruction，
        // 会直接拒绝建索引。这里不能让它抛出去：createIndex 在 ensureCollection 里，
        // 一抛就是每次 upsert / search 都失败，等于整个 RAG 写入路径挂掉。
        // 退回 AUTOINDEX 让服务端自选索引，至少保证可用（检索质量由服务端决定）。
        String hnswError = resp == null ? "空响应"
                : (resp.getException() == null ? "status=" + resp.getStatus() : resp.getException().getMessage());
        log.warn("建 HNSW 索引被拒绝({})，改用 AUTOINDEX: collection={}", hnswError, name);

        CreateIndexParam auto = CreateIndexParam.newBuilder()
                .withCollectionName(name)
                .withFieldName(VECTOR_FIELD)
                .withIndexType(IndexType.AUTOINDEX)
                .withMetricType(metricType)
                .build();
        R<?> fallback = client.createIndex(auto);
        if (fallback != null && fallback.getStatus() != null && fallback.getStatus() == 0) {
            log.info("集合 {} 改用 AUTOINDEX（服务端自选索引类型）", name);
            return;
        }
        check(fallback, "createIndex(" + name + ")");
    }

    /** 读取既有集合的向量维度；读不到返回 -1（交给 Milvus 在写入时报错） */
    private int existingDimension(String name) {
        R<DescribeCollectionResponse> resp = client.describeCollection(
                DescribeCollectionParam.newBuilder().withCollectionName(name).build());
        check(resp, "describeCollection(" + name + ")");
        for (var field : resp.getData().getSchema().getFieldsList()) {
            if (!VECTOR_FIELD.equals(field.getName())) {
                continue;
            }
            for (KeyValuePair kv : field.getTypeParamsList()) {
                if ("dim".equals(kv.getKey())) {
                    return Integer.parseInt(kv.getValue());
                }
            }
        }
        return -1;
    }

    @Override
    public void upsert(VectorRecord record) {
        int dimension = record.getEmbedding().length;
        ensureCollection(record.getCollection(), dimension);
        List<InsertParam.Field> fields = new ArrayList<>();
        fields.add(new InsertParam.Field(ID_FIELD, Collections.singletonList(record.getId())));
        fields.add(new InsertParam.Field(USER_FIELD, Collections.singletonList(nullToEmpty(record.getUserId()))));
        fields.add(new InsertParam.Field(REF_FIELD, Collections.singletonList(nullToEmpty(record.getRefId()))));
        Long createDate = record.getCreateDate() == null ? Long.valueOf(0L) : record.getCreateDate();
        fields.add(new InsertParam.Field(DATE_FIELD, Collections.singletonList(createDate)));
        fields.add(new InsertParam.Field(VECTOR_FIELD, Collections.singletonList(toFloatList(record.getEmbedding()))));

        UpsertParam param = UpsertParam.newBuilder()
                .withCollectionName(collectionName(record.getCollection()))
                .withFields(fields)
                .build();
        check(client.upsert(param), "upsert(" + record.getCollection() + ")");
    }

    @Override
    public List<MilvusScoredId> search(VectorCollection collection, String userId,
                                       float[] queryVector, int topK) {
        ensureCollection(collection, queryVector.length);
        String name = collectionName(collection);
        SearchParam param = SearchParam.newBuilder()
                .withCollectionName(name)
                .withMetricType(metricType)
                .withVectorFieldName(VECTOR_FIELD)
                .withTopK(topK)
                .withVectors(Collections.singletonList(toFloatList(queryVector)))
                .withExpr(userExpr(collection, userId))
                .withOutFields(Collections.singletonList(ID_FIELD))
                // 写后读一致性：刚写入的记忆必须能被下一轮对话检索到，不能走 eventual
                .withConsistencyLevel(ConsistencyLevelEnum.STRONG)
                .withParams(searchExtraParam)
                .build();

        R<SearchResults> resp = client.search(param);
        check(resp, "search(" + name + ")");
        SearchResultsWrapper wrapper = new SearchResultsWrapper(resp.getData().getResults());
        List<MilvusScoredId> hits = new ArrayList<>();
        for (SearchResultsWrapper.IDScore score : wrapper.getIDScore(0)) {
            hits.add(new MilvusScoredId(score.getStrID(), score.getScore()));
        }
        return hits;
    }

    @Override
    public void delete(VectorCollection collection, String userId, String refId) {
        String expr = deleteExpr(collection, userId, refId);
        if (expr == null) {
            log.warn("Milvus 删除条件为空，跳过: collection={} userId={}", collection, userId);
            return;
        }
        DeleteParam param = DeleteParam.newBuilder()
                .withCollectionName(collectionName(collection))
                .withExpr(expr)
                .build();
        check(client.delete(param), "delete(" + collection + ")");
    }

    @Override
    public boolean ping() {
        try {
            R<?> resp = client.checkHealth();
            return resp.getStatus() != null && resp.getStatus() == 0;
        } catch (Exception e) {
            log.warn("Milvus 探活失败: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public void dropCollection(VectorCollection collection) {
        String name = collectionName(collection);
        try {
            if (ready.remove(collection)) {
                client.releaseCollection(
                        ReleaseCollectionParam.newBuilder().withCollectionName(name).build());
            }
            check(client.dropCollection(DropCollectionParam.newBuilder().withCollectionName(name).build()),
                    "dropCollection(" + name + ")");
            log.info("Milvus 集合已删除: {}", name);
        } catch (Exception e) {
            log.warn("Milvus 删除集合失败: {} cause={}", name, e.getMessage());
        }
    }

    @Override
    public void close() {
        try {
            client.close();
        } catch (Exception e) {
            log.warn("Milvus 客户端关闭异常: {}", e.getMessage());
        }
    }

    // ================= 表达式与工具 =================

    /** 用户维度的过滤表达式；LORE 是公共语料，user_id 落空串 */
    private String userExpr(VectorCollection collection, String userId) {
        if (collection == VectorCollection.LORE) {
            return USER_FIELD + " == \"\"";
        }
        return USER_FIELD + " == \"" + escape(userId) + "\"";
    }

    /**
     * 删除表达式，口径与 {@link MysqlVectorStore#delete} 逐条对齐：
     * MEMORY 的 refId 是主键 id，DIARY/LORE 的 refId 是业务关联 ID；两者都为空时返回 null 表示不删。
     */
    private String deleteExpr(VectorCollection collection, String userId, String refId) {
        List<String> conditions = new ArrayList<>();
        if (collection == VectorCollection.LORE) {
            conditions.add(USER_FIELD + " == \"\"");
            if (refId != null) {
                conditions.add(REF_FIELD + " == \"" + escape(refId) + "\"");
            }
        } else if (collection == VectorCollection.MEMORY) {
            if (userId != null) {
                conditions.add(USER_FIELD + " == \"" + escape(userId) + "\"");
            }
            if (refId != null) {
                conditions.add(ID_FIELD + " == \"" + escape(refId) + "\"");
            }
        } else {
            if (userId != null) {
                conditions.add(USER_FIELD + " == \"" + escape(userId) + "\"");
            }
            if (refId != null) {
                conditions.add(REF_FIELD + " == \"" + escape(refId) + "\"");
            }
        }
        return conditions.isEmpty() ? null : String.join(" && ", conditions);
    }

    /** Milvus 表达式是类 SQL 字符串，双引号和反斜杠必须转义，否则会被拼出注入式表达式 */
    private String escape(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private List<Float> toFloatList(float[] vector) {
        List<Float> list = new ArrayList<>(vector.length);
        for (float v : vector) {
            list.add(v);
        }
        return list;
    }

    private String collectionName(VectorCollection collection) {
        switch (collection) {
            case MEMORY:
                return "celeste_memory";
            case DIARY:
                return "celeste_diary";
            case LORE:
                return "celeste_lore";
            default:
                throw new IllegalArgumentException("未知向量集合: " + collection);
        }
    }

    /** 统一校验 gRPC 返回码：非 0 一律抛异常，让上层决定降级 */
    private void check(R<?> resp, String action) {
        if (resp == null) {
            throw new IllegalStateException("Milvus " + action + " 返回空响应");
        }
        if (resp.getStatus() != null && resp.getStatus() != 0) {
            throw new IllegalStateException("Milvus " + action + " 失败: "
                    + (resp.getException() == null ? "status=" + resp.getStatus() : resp.getException().getMessage()));
        }
    }
}
