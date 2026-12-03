package com.mszlu.blog.impl;

import com.mszlu.blog.service.vector.MilvusGateway;
import com.mszlu.blog.service.vector.MilvusScoredId;
import com.mszlu.blog.service.vector.VectorCollection;
import com.mszlu.blog.service.vector.VectorRecord;
import io.milvus.client.MilvusServiceClient;
import io.milvus.grpc.DescribeIndexResponse;
import io.milvus.grpc.IndexDescription;
import io.milvus.grpc.KeyValuePair;
import io.milvus.param.ConnectParam;
import io.milvus.param.R;
import io.milvus.param.index.DescribeIndexParam;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 真实 Milvus 的契约测试：验证「SDK 调用参数是否被服务端接受」——
 * 集合 schema、HNSW 索引参数、标量过滤表达式、upsert 覆盖语义、删除语义。
 * <p>
 * 这些是内存桩验证不了的部分（桩只保证逻辑语义），也是接向量库时最容易踩的地方：
 * VarChar 主键长度、表达式转义、索引 metric 与查询 metric 不一致导致报错。
 * <p>
 * 默认跳过。端点由环境变量决定，本地与托管集群（Zilliz Cloud）用同一套用例：
 * <pre>
 * # 本地 Docker
 * docker compose -f docker-compose.milvus.yml up -d
 * MILVUS_IT=true mvn -pl blog-api test -Dtest=MilvusGatewayIntegrationTest
 *
 * # Zilliz Cloud（TLS + token 鉴权）
 * MILVUS_IT=true MILVUS_IT_HOST=in03-xxx.serverless.aws-eu-central-1.cloud.zilliz.com \
 *   MILVUS_IT_PORT=443 MILVUS_IT_SECURE=true \
 *   MILVUS_IT_USER=token MILVUS_IT_PASSWORD=&lt;api-key&gt; \
 *   mvn -pl blog-api test -Dtest=MilvusGatewayIntegrationTest
 * </pre>
 * 测试结束会 drop 掉用到的集合，但这会连真实数据一起清掉——**只在空库或本地库上跑**。
 * 托管集群上每个用例也会 drop 一次（这是保证用例可重复的前提），别在有生产数据的环境执行。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "MILVUS_IT", matches = "true")
class MilvusGatewayIntegrationTest {

    private static final String USER_A = "it-user-a";
    private static final String USER_B = "it-user-b";
    private static final int DIM = 4;

    /** 端点全部走环境变量：同一套用例既可打本地 Docker，也可打 Zilliz Cloud */
    private static final String HOST = env("MILVUS_IT_HOST", "127.0.0.1");
    private static final int PORT = Integer.parseInt(env("MILVUS_IT_PORT", "19530"));
    private static final boolean SECURE = Boolean.parseBoolean(env("MILVUS_IT_SECURE", "false"));
    private static final String USER = env("MILVUS_IT_USER", "");
    private static final String PASSWORD = env("MILVUS_IT_PASSWORD", "");
    /** 托管服务的 API Key（Zilliz Cloud）：非空时优先于账号密码 */
    private static final String TOKEN = env("MILVUS_IT_TOKEN", "");
    private static final String DATABASE = env("MILVUS_IT_DATABASE", "");
    /** 跨境到托管集群建连要几秒，默认比本地宽；本地场景自动更快返回，不影响失败判定 */
    private static final long TIMEOUT_MS = Long.parseLong(env("MILVUS_IT_TIMEOUT_MS", "20000"));

    private SdkMilvusGateway gateway;

    @BeforeAll
    void setUp() {
        gateway = new SdkMilvusGateway(HOST, PORT, DATABASE, USER, PASSWORD, TOKEN, SECURE, TIMEOUT_MS,
                "COSINE", 16, 200, 64);
        // 上一轮可能残留维度不同的集合（换 embedding 模型后维度会变），先清干净
        for (VectorCollection collection : VectorCollection.values()) {
            gateway.dropCollection(collection);
        }
        assertTrue(gateway.ping(), "Milvus 未就绪：" + HOST + ":" + PORT + " tls=" + SECURE
                + " —— 本地请先 docker compose -f docker-compose.milvus.yml up -d，"
                + "托管集群请检查 MILVUS_IT_USER / MILVUS_IT_PASSWORD");
    }

    @AfterAll
    void tearDown() {
        if (gateway == null) {
            return;
        }
        for (VectorCollection collection : VectorCollection.values()) {
            gateway.dropCollection(collection);
        }
        gateway.close();
    }

    /**
     * 每个用例前清空集合。
     * <p>
     * 内存桩每次测试新建 store，用例天然隔离；真集群上集合是持久的，而 JUnit 的方法顺序不按源码顺序，
     * 不清理会让「按 user_id 过滤」「相似度 top1」这类断言读到上一个用例写的数据
     * （实测：roundTrip 期望 m1 却召回上个用例的 a1，filtersByUser 期望 1 条却得到 2 条）。
     */
    @BeforeEach
    void resetCollections() {
        for (VectorCollection collection : VectorCollection.values()) {
            gateway.dropCollection(collection);
        }
    }

    @Test
    @DisplayName("集合可建、可写、可按相似度召回")
    void upsertAndSearch_roundTrip() {
        gateway.upsert(memory("m1", USER_A, new float[]{1f, 0f, 0f, 0f}));
        gateway.upsert(memory("m2", USER_A, new float[]{0.8f, 0.6f, 0f, 0f}));
        gateway.upsert(memory("m3", USER_A, new float[]{0f, 1f, 0f, 0f}));

        List<MilvusScoredId> hits = gateway.search(VectorCollection.MEMORY, USER_A,
                new float[]{1f, 0f, 0f, 0f}, 3);

        assertEquals(3, hits.size());
        assertEquals("m1", hits.get(0).getId());
        assertEquals("m2", hits.get(1).getId());
        // COSINE 下完全一致的向量相似度应接近 1
        assertEquals(1.0, hits.get(0).getSimilarity(), 1e-3);
    }

    @Test
    @DisplayName("user_id 标量过滤生效：查不到别的用户")
    void search_filtersByUser() {
        gateway.upsert(memory("a1", USER_A, new float[]{1f, 0f, 0f, 0f}));
        gateway.upsert(memory("b1", USER_B, new float[]{1f, 0f, 0f, 0f}));

        List<MilvusScoredId> hitsA = gateway.search(VectorCollection.MEMORY, USER_A,
                new float[]{1f, 0f, 0f, 0f}, 10);

        assertEquals(1, hitsA.size());
        assertEquals("a1", hitsA.get(0).getId());
    }

    @Test
    @DisplayName("upsert 同主键是覆盖不是新增")
    void upsert_overwritesSamePrimaryKey() {
        gateway.upsert(memory("dup", USER_A, new float[]{1f, 0f, 0f, 0f}));
        gateway.upsert(memory("dup", USER_A, new float[]{0f, 0f, 0f, 1f}));

        List<MilvusScoredId> hits = gateway.search(VectorCollection.MEMORY, USER_A,
                new float[]{0f, 0f, 0f, 1f}, 10);

        long dupCount = hits.stream().filter(hit -> "dup".equals(hit.getId())).count();
        assertEquals(1, dupCount, "同主键必须只有一条，否则重复记忆会挤占上下文");
    }

    @Test
    @DisplayName("按 refId 删除：同一篇日记的分片整组清掉，其他日记不动")
    void delete_byRefId() {
        gateway.upsert(chunk("c1", USER_A, "diary-1"));
        gateway.upsert(chunk("c2", USER_A, "diary-1"));
        gateway.upsert(chunk("c3", USER_A, "diary-2"));

        gateway.delete(VectorCollection.DIARY, USER_A, "diary-1");

        List<MilvusScoredId> hits = gateway.search(VectorCollection.DIARY, USER_A,
                new float[]{1f, 0f, 0f, 0f}, 10);
        assertEquals(1, hits.size());
        assertEquals("c3", hits.get(0).getId());
    }

    @Test
    @DisplayName("公共语料用空 user_id 隔离，普通用户搜不到也不污染")
    void lore_usesEmptyUserId() {
        VectorRecord lore = VectorRecord.forChunk(VectorCollection.LORE, null, "lore", null,
                "设定", "世界观的静态语料", System.currentTimeMillis(), new float[]{1f, 0f, 0f, 0f});
        lore.setId("lore-1");
        gateway.upsert(lore);

        List<MilvusScoredId> loreHits = gateway.search(VectorCollection.LORE, null,
                new float[]{1f, 0f, 0f, 0f}, 10);
        List<MilvusScoredId> userHits = gateway.search(VectorCollection.DIARY, USER_A,
                new float[]{1f, 0f, 0f, 0f}, 10);

        assertFalse(loreHits.isEmpty());
        assertEquals("lore-1", loreHits.get(0).getId());
        assertTrue(userHits.stream().noneMatch(hit -> "lore-1".equals(hit.getId())));
    }

    @Test
    @DisplayName("HNSW 索引参数 M=16 / efConstruction=200 被服务端接受并落到索引元数据")
    void indexParams_hnswAsConfigured() {
        // 触发建集合 + 建索引
        gateway.upsert(memory("idx-1", USER_A, new float[]{1f, 0f, 0f, 0f}));

        // 用裸客户端回查索引元数据：网关只暴露业务语义，describeIndex 是排障口子
        MilvusServiceClient raw = new MilvusServiceClient(rawConnect().build());
        try {
            R<DescribeIndexResponse> resp = raw.describeIndex(DescribeIndexParam.newBuilder()
                    .withCollectionName("celeste_memory").build());
            assertEquals(Integer.valueOf(0), resp.getStatus(),
                    "describeIndex 失败: " + (resp.getException() == null ? "unknown" : resp.getException().getMessage()));

            // Milvus 把索引参数拆成 index_type / metric_type 两个顶层键，
            // M、efConstruction 可能作为独立键，也可能整体塞进 params 的 JSON 字符串里，两种形态都认
            Map<String, String> params = new HashMap<>();
            for (IndexDescription desc : resp.getData().getIndexDescriptionsList()) {
                for (KeyValuePair kv : desc.getParamsList()) {
                    params.put(kv.getKey(), kv.getValue());
                }
            }
            String nested = params.getOrDefault("params", "");

            String indexType = params.get("index_type");
            // 把服务端真实回读的索引参数打出来：接新集群时这一行就是「参数到底有没有生效」的证据
            System.out.println("[索引] 服务端回读=" + params);
            // 托管集群（Zilliz Cloud Serverless）会把 HNSW 请求改写成 AUTOINDEX，M / efConstruction 由服务端决定；
            // 这种情况下只校验「索引确实建起来了 + metric 正确」，自建环境仍严格校验 HNSW 与自定义参数。
            assertTrue("HNSW".equals(indexType) || "AUTOINDEX".equals(indexType),
                    "索引类型异常，实际=" + params);
            assertEquals("COSINE", params.get("metric_type"), "metric 未按配置落库，实际=" + params);
            if ("AUTOINDEX".equals(indexType)) {
                System.out.println("[索引] 服务端返回 AUTOINDEX（托管集群自选索引），跳过 M / efConstruction 断言");
                return;
            }
            assertTrue("16".equals(params.get("M")) || nested.contains("\"M\":16"),
                    "M 未按 M=16 落库，实际 params=" + params);
            assertTrue("200".equals(params.get("efConstruction")) || nested.contains("\"efConstruction\":200"),
                    "efConstruction 未按 200 落库，实际 params=" + params);
        } finally {
            raw.close();
        }
    }

    @Test
    @DisplayName("user_id 含双引号和反斜杠时表达式转义正确：不报解析错，也不串用户")
    void search_exprEscapesQuoteAndBackslash() {
        // 真实字符是：u-\"x （反斜杠 + 双引号），不转义会被拼成 u-\"x" 这样的残破表达式
        String tricky = "u-\\\"x";

        gateway.upsert(memory("t1", tricky, new float[]{1f, 0f, 0f, 0f}));
        gateway.upsert(memory("t2", USER_A, new float[]{1f, 0f, 0f, 0f}));

        List<MilvusScoredId> hits = gateway.search(VectorCollection.MEMORY, tricky,
                new float[]{1f, 0f, 0f, 0f}, 10);

        assertEquals(1, hits.size(), "转义失败会解析报错或多召回别的用户");
        assertEquals("t1", hits.get(0).getId());
    }

    /** 裸连参数：只在真的配了账号密码时才带鉴权，否则本地无鉴权实例会被多余 token 干扰 */
    private static ConnectParam.Builder rawConnect() {
        ConnectParam.Builder builder = ConnectParam.newBuilder()
                .withHost(HOST).withPort(PORT).withSecure(SECURE)
                .withConnectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
                .withRpcDeadline(TIMEOUT_MS, TimeUnit.MILLISECONDS);
        if (!DATABASE.isBlank()) {
            builder.withDatabaseName(DATABASE);
        }
        if (!TOKEN.isBlank()) {
            // 托管服务：只认裸 key，走 withToken；拼成 user:key 一律 UNAUTHENTICATED
            builder.withToken(TOKEN);
        } else if (!USER.isBlank() && !PASSWORD.isBlank()) {
            if ("token".equalsIgnoreCase(USER)) {
                builder.withToken(PASSWORD);
            } else {
                builder.withAuthorization(USER, PASSWORD);
            }
        }
        return builder;
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private VectorRecord memory(String id, String userId, float[] vector) {
        return VectorRecord.forMemory(id, userId, vector);
    }

    private VectorRecord chunk(String id, String userId, String refId) {
        VectorRecord record = VectorRecord.forChunk(VectorCollection.DIARY, userId, "diary", refId,
                "标题", "内容", System.currentTimeMillis(), new float[]{1f, 0f, 0f, 0f});
        record.setId(id);
        return record;
    }
}
