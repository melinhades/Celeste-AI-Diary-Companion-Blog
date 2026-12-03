package com.mszlu.blog.service.ai;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 四页 AI 延迟优化的量化验证：本机 HttpServer 当 embedding 上游，不碰真实服务商。
 *
 * <p>对应 {@code .trae/specs/ai-latency-four-pages.md} 第四节「每条必须出数字」里的 P0 项
 * 「query 向量 LRU」：一轮 {@code /chat} 中 {@code getRelevant()} 与 {@code searchContext()}
 * 会把同一句话各 embed 一次，改前 2 次网络往返、改后 1 次。真实 bge-m3 单程实测
 * 0.44~0.46s，也就是每轮白烧约 0.9s。
 *
 * <p>降级链 / 分档预算 / 首帧看门狗的行为验证在 {@code AiClientFastFallbackTest}，
 * 圆桌旁路任务与会议线程隔离的验证在 {@code RoundtableEngineE2eTest}，这里不重复。
 */
class AiLatencyFourPagesTest {

    /** 模拟一次 embedding 往返；取 250ms 只是让「命中缓存」在墙钟上可测，不代表真实上游 */
    private static final long UPSTREAM_DELAY_MS = 250L;

    private HttpServer server;
    private ExecutorService pool;
    private AiClient client;
    private final AtomicInteger embedCalls = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        pool = Executors.newFixedThreadPool(2);
        server.setExecutor(pool);
        server.createContext("/embeddings", ex -> {
            embedCalls.incrementAndGet();
            try {
                Thread.sleep(UPSTREAM_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "{\"data\":[{\"embedding\":[0.1,0.2,0.3]}]}"
                    .getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(body);
            }
        });
        server.start();

        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = new AiClient();
        ReflectionTestUtils.setField(client, "baseUrl", base);
        ReflectionTestUtils.setField(client, "embedBaseUrl", base);
        ReflectionTestUtils.setField(client, "apiKey", "system-key");
        // 给独立 embedding Key：绕过 BYOK / 用户 Key 解析，本测试只关心缓存行为
        ReflectionTestUtils.setField(client, "embedApiKey", "embed-key");
        ReflectionTestUtils.setField(client, "embeddingModel", "bge-m3");
        ReflectionTestUtils.setField(client, "embedCacheSize", 256);
        ReflectionTestUtils.setField(client, "embedCacheTtlMs", 600000L);
        ReflectionTestUtils.setField(client, "connectTimeout", 1000);
        ReflectionTestUtils.setField(client, "readTimeout", 3000);
        ReflectionTestUtils.setField(client, "quickBudgetMs", 0);
        ReflectionTestUtils.setField(client, "longBudgetMs", 0);
        ReflectionTestUtils.setField(client, "minIntervalMs", 0L);
        client.init();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
        pool.shutdownNow();
    }

    @Test
    @DisplayName("同一句话一轮里被 embed 两次：第二次走缓存，0 网络")
    void embed_sameTextTwice_secondCallHitsCache() {
        long t1 = System.currentTimeMillis();
        float[] v1 = client.embed("今天想聊聊爬山的事");
        long firstMs = System.currentTimeMillis() - t1;

        long t2 = System.currentTimeMillis();
        float[] v2 = client.embed("今天想聊聊爬山的事");
        long secondMs = System.currentTimeMillis() - t2;

        assertNotNull(v1);
        assertArrayEquals(v1, v2, 0.0f);
        assertEquals(1, embedCalls.get(), "同一句话只应打一次上游");
        assertTrue(secondMs < 50, "命中缓存不该再花上游时间，实际 " + secondMs + "ms");

        System.out.printf(Locale.ROOT,
                "%n[重复 embed] 改前 2 次网络 / 改后 1 次；模拟上游 250ms → 首调 %dms、"
                        + "缓存命中 %dms，每轮省 ~%dms%n"
                        + "  （真实 bge-m3 实测单次 0.44~0.46s，一轮 /chat 原白烧 ~0.9s）%n",
                firstMs, secondMs, firstMs - secondMs);
    }

    @Test
    @DisplayName("缓存键带端点+模型：换模型不会复用别的服务的向量")
    void embed_cacheKey_isolatedByModelAndEndpoint() {
        client.embed("同一句话");
        assertEquals(1, embedCalls.get());

        ReflectionTestUtils.setField(client, "embeddingModel", "another-embed-model");
        client.embed("同一句话");
        assertEquals(2, embedCalls.get(), "换了 embedding 模型必须重新请求");

        ReflectionTestUtils.setField(client, "embeddingModel", "bge-m3");
        client.embed("同一句话");
        assertEquals(2, embedCalls.get(), "换回原模型应命中之前的缓存");

        System.out.printf(Locale.ROOT,
                "%n[缓存键隔离] 同端点同模型命中；换模型重新请求，BYOK 换 embedding 服务不串味%n");
    }
}
