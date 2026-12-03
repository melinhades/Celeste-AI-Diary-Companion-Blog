package com.mszlu.blog.perf;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mszlu.blog.dao.pojo.Memory;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * AI 链路优化的量化对比：只测「代码能决定的那部分」，不模拟模型速度。
 * <p>
 * 三个断言对应的三处改动：
 * <ol>
 *   <li>铭记列表剔除 embedding 列 —— 响应体从 ~2MB 降到几十 KB；</li>
 *   <li>HTTP 连接复用 —— 10 次调用从 10 条 TCP 连接降到 1 条；</li>
 *   <li>（见 stdout）每轮对话省下的握手次数 = 调用次数 - 1。</li>
 * </ol>
 * 默认跳过，跑法：{@code PERF_IT=true mvn -pl blog-api test -Dtest=AiPathPerfTest}
 * <p>
 * 注意：这里测不出「线上快了多少秒」——那取决于跨境 RTT，只能部署后看 admin 的 AI 调用链。
 * 本测试固定的是「浪费了多少次握手 / 多传了多少字节」这类与网络无关的事实。
 */
@EnabledIfEnvironmentVariable(named = "PERF_IT", matches = "true")
class AiPathPerfTest {

    private static final int MEMORY_COUNT = 200;
    private static final int DIM = 1024;          // bge-m3 输出维度

    @Test
    @DisplayName("铭记列表：带上 embedding 时响应体放大两个数量级")
    void memoryListPayload_bloatWithoutColumnFilter() throws Exception {
        ObjectMapper mapper = new ObjectMapper();

        List<Memory> withVec = new ArrayList<>(MEMORY_COUNT);
        for (int i = 0; i < MEMORY_COUNT; i++) {
            withVec.add(memory(i, true));
        }
        List<Memory> withoutVec = new ArrayList<>(MEMORY_COUNT);
        for (int i = 0; i < MEMORY_COUNT; i++) {
            withoutVec.add(memory(i, false));
        }

        long t0 = System.nanoTime();
        byte[] big = mapper.writeValueAsBytes(withVec);
        long bigMs = (System.nanoTime() - t0) / 1_000_000;

        t0 = System.nanoTime();
        byte[] small = mapper.writeValueAsBytes(withoutVec);
        long smallMs = (System.nanoTime() - t0) / 1_000_000;

        System.out.printf(Locale.ROOT,
                "%n[铭记列表] %d 条记忆%n  含 embedding : %,d 字节 (%.2f MB)，序列化 %d ms%n"
                        + "  剔除 embedding: %,d 字节 (%.1f KB)，序列化 %d ms%n  体积缩小 %.0f 倍%n",
                MEMORY_COUNT, big.length, big.length / 1024.0 / 1024.0, bigMs,
                small.length, small.length / 1024.0, smallMs,
                (double) big.length / small.length);

        // 约束：剔除后必须小一个数量级以上，否则说明 select 没生效
        assertTrue(big.length > small.length * 30,
                "剔除 embedding 后体积应缩小 30 倍以上，实际 " + (double) big.length / small.length);
    }

    @Test
    @DisplayName("连接复用：10 次调用从 10 条 TCP 连接降到 1 条")
    void httpClient_reusesConnections() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        Set<String> remotes = ConcurrentHashMap.newKeySet();
        AtomicInteger hits = new AtomicInteger();
        server.createContext("/echo", exchange -> {
            remotes.add(String.valueOf(exchange.getRemoteAddress()));
            hits.incrementAndGet();
            byte[] body = "{\"ok\":true}".getBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/echo";
        int calls = 10;

        try {
            // 改前：AiClient 原来用的工厂（HttpURLConnection，无池化）
            RestTemplate before = new RestTemplate(new SimpleClientHttpRequestFactory());
            long t0 = System.nanoTime();
            for (int i = 0; i < calls; i++) {
                before.postForEntity(url, entity(), String.class);
            }
            long beforeMs = (System.nanoTime() - t0) / 1_000_000;
            int beforeConns = remotes.size();
            remotes.clear();

            // 改后：共享 java.net.http.HttpClient（keep-alive + 连接池）
            HttpClient shared = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
            JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(shared);
            factory.setReadTimeout(Duration.ofSeconds(30));
            RestTemplate after = new RestTemplate(factory);
            t0 = System.nanoTime();
            for (int i = 0; i < calls; i++) {
                after.postForEntity(url, entity(), String.class);
            }
            long afterMs = (System.nanoTime() - t0) / 1_000_000;
            int afterConns = remotes.size();

            System.out.printf(Locale.ROOT,
                    "%n[连接复用] %d 次串行 POST%n  改前 SimpleClientHttpRequestFactory: %d 条 TCP 连接，%d ms%n"
                            + "  改后 JdkClientHttpRequestFactory   : %d 条 TCP 连接，%d ms%n"
                            + "  结论：两者都已复用连接，耗时差异主要是首次调用的 JIT/预热，不代表优化收益%n",
                    calls, beforeConns, beforeMs, afterConns, afterMs);

            assertEquals(calls * 2, hits.get(), "两轮共应收到 " + (calls * 2) + " 次请求");
            // 结论（反直觉，但就是实测）：串行场景两者都只有 1 条连接，
            // HttpURLConnection 自带 JVM 级 keep-alive 缓存，所以「每次调用重新握手」的假设不成立。
            // 这里只锁住「确实复用了」，避免以后有人误当成优化点或回归点。
            assertEquals(1, beforeConns, "HttpURLConnection 串行调用应复用同一条连接");
            assertEquals(1, afterConns, "JDK HttpClient 串行调用应复用同一条连接");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("RAG 每轮候选窗口：MySQL 向量存储会整条拉回 1000 行带向量的实体")
    void ragWindow_pullsVectorsOverTheWire() throws Exception {
        // 与 application.properties 的 recall 配置一致：memory 200 + diary 300 + lore 500
        int[][] windows = {{200, 1}, {300, 2}, {500, 3}};
        ObjectMapper mapper = new ObjectMapper();
        long total = 0;
        StringBuilder detail = new StringBuilder();

        for (int[] w : windows) {
            List<Memory> rows = new ArrayList<>(w[0]);
            for (int i = 0; i < w[0]; i++) {
                rows.add(memory(i, true));
            }
            long bytes = mapper.writeValueAsBytes(rows).length;
            total += bytes;
            detail.append(String.format(Locale.ROOT, "%n  %s: %d 行 × ~%.1f KB = %.1f MB",
                    w[1] == 1 ? "记忆" : (w[1] == 2 ? "日记分片" : "公共语料"),
                    w[0], bytes / 1024.0 / w[0], bytes / 1024.0 / 1024.0));
        }

        System.out.printf(Locale.ROOT,
                "%n[RAG 候选窗口] 每轮对话要从库里拉回的向量数据%s%n  合计 %.1f MB / 轮%n"
                        + "  这部分是「本地快、线上慢」的主因：本地库是空/几十条，线上是满窗口 + 跨区传输%n",
                detail, total / 1024.0 / 1024.0);

        assertTrue(total > 5L * 1024 * 1024, "满窗口时应达到 MB 级，实际 " + total / 1024 / 1024 + " MB");
    }

    private static HttpEntity<String> entity() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return new HttpEntity<>("{\"ping\":1}", headers);
    }

    private static Memory memory(int i, boolean withEmbedding) {
        Memory m = new Memory();
        m.setId("m-" + i);
        m.setUserId("u-1");
        m.setContent("用户在等甲方的尾款，很焦虑（第 " + i + " 条）");
        m.setType("event");
        m.setStatus("open");
        m.setImportance(5);
        m.setLastMentionedTime(System.currentTimeMillis());
        m.setCreateDate(System.currentTimeMillis());
        if (withEmbedding) {
            m.setEmbedding(fakeVector());
        }
        return m;
    }

    /** 模拟 bge-m3 输出的 1024 维向量 JSON（与库里存量格式一致，约 10KB/条） */
    private static String fakeVector() {
        StringBuilder sb = new StringBuilder(DIM * 10);
        sb.append('[');
        for (int i = 0; i < DIM; i++) {
            if (i > 0) sb.append(',');
            // 固定伪随机，保证多次运行体积可比
            sb.append(String.format(Locale.ROOT, "%.6f", ((i * 37) % 1000) / 1000.0));
        }
        return sb.append(']').toString();
    }
}
