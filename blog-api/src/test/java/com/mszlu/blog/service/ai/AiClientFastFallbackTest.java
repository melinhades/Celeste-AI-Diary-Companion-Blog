package com.mszlu.blog.service.ai;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 降级到快模型的三种触发场景，全部用本机 HttpServer 当上游，不碰真实服务商。
 *
 * <p>为什么要有这个降级：主模型被限流（429 / 智谱 1305）或上游排长队时，
 * 用户看到的是「正在输入」一直转，而快模型服务商（硅基流动）此刻是好的。
 * 与其干等或者直接报错，不如换一家把话说完——用户在乎的是有没有回应，不是哪个模型回应的。</p>
 *
 * <p>同时钉住一条底线：<b>BYOK 用户永远不降级</b>。他的 Key 属于他自己的服务商，
 * 拿去请求我们配置的快模型端点属于越权使用，这不是性能问题。</p>
 */
class AiClientFastFallbackTest {

    private HttpServer server;
    private ExecutorService serverPool;
    private AiClient client;

    private final AtomicInteger mainCalls = new AtomicInteger();
    private final AtomicInteger fastCalls = new AtomicInteger();
    /** 卡住主端点用的闸门：测试结束才放行，避免 handler 线程泄漏 */
    private final CountDownLatch release = new CountDownLatch(1);

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serverPool = Executors.newFixedThreadPool(4);
        server.setExecutor(serverPool);

        // 主端点：挂上具体行为后由各用例覆盖
        server.createContext("/main/chat/completions", exchange -> {
            mainCalls.incrementAndGet();
            reply(exchange, 429, "{\"error\":{\"code\":\"1305\",\"message\":\"该模型当前访问量过大\"}}");
        });
        replaceContext("/fast/chat/completions", exchange -> {
            fastCalls.incrementAndGet();
            reply(exchange, 200, "{\"choices\":[{\"message\":{\"content\":\"来自快模型\"}}]}");
        });
        server.start();

        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = new AiClient();
        ReflectionTestUtils.setField(client, "baseUrl", base + "/main");
        ReflectionTestUtils.setField(client, "apiKey", "system-key");
        ReflectionTestUtils.setField(client, "model", "main-model");
        ReflectionTestUtils.setField(client, "fastBaseUrl", base + "/fast");
        ReflectionTestUtils.setField(client, "fastApiKey", "fast-key");
        ReflectionTestUtils.setField(client, "fastModel", "fast-model");
        ReflectionTestUtils.setField(client, "connectTimeout", 1000);
        ReflectionTestUtils.setField(client, "readTimeout", 3000);
        ReflectionTestUtils.setField(client, "minIntervalMs", 0L);
        ReflectionTestUtils.setField(client, "maxRetries", 0);
        ReflectionTestUtils.setField(client, "rateLimitRetries", 0);
        ReflectionTestUtils.setField(client, "rateLimitBackoffMs", 1L);
        ReflectionTestUtils.setField(client, "firstFrameTimeoutMs", 300);
        ReflectionTestUtils.setField(client, "fastFallbackEnabled", true);
        ReflectionTestUtils.setField(client, "circuitFailureThreshold", 100);
        ReflectionTestUtils.setField(client, "circuitOpenDurationMs", 1000L);
        client.init();
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        server.stop(0);
        serverPool.shutdownNow();
    }

    @Test
    @DisplayName("非流式 429：本地退避用尽后换快模型，用户拿到的是回复而不是空")
    void chat_onRateLimited_fallsBackToFastModel() {
        String reply = client.chat(Collections.singletonList(new AiMessage("user", "在吗")), false, "main-model");

        assertEquals("来自快模型", reply);
        assertTrue(mainCalls.get() >= 1, "主模型必须先被试过");
        assertEquals(1, fastCalls.get());
    }

    @Test
    @DisplayName("流式首帧超时：上游只回头不回字时掐掉这条流，改由快模型说完")
    void stream_onFirstFrameTimeout_fallsBackToFastModel() {
        useSlowMainHandler(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            // 只吐一个注释帧把响应头冲出来，之后一个字都不给 —— 正是限流风暴时的样子
            write(exchange, ": ping\n\n");
            awaitRelease();
        });
        replaceContext("/fast/chat/completions", exchange -> {
            fastCalls.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            write(exchange, "data: {\"choices\":[{\"delta\":{\"content\":\"快模型\"}}]}\n\n");
            write(exchange, "data: {\"choices\":[{\"delta\":{\"content\":\"接住了\"}}]}\n\n");
            write(exchange, "data: [DONE]\n\n");
            exchange.close();
        });

        List<String> deltas = new ArrayList<>();
        String text = client.streamChat(Collections.singletonList(new AiMessage("user", "在吗")), deltas::add);

        assertEquals("快模型接住了", text);
        assertEquals(2, deltas.size(), "增量应当来自快模型那一路");
        assertEquals(1, fastCalls.get());
    }

    @Test
    @DisplayName("连响应头都不给（网关在排队）：同样算首帧超时，一样降级")
    void stream_onHeaderStall_fallsBackToFastModel() {
        useSlowMainHandler(exchange -> {
            // 头都不冲出来：客户端 send() 一直阻塞到首帧预算耗尽
            awaitRelease();
        });
        replaceContext("/fast/chat/completions", exchange -> {
            fastCalls.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            write(exchange, "data: {\"choices\":[{\"delta\":{\"content\":\"兜底\"}}]}\n\n");
            write(exchange, "data: [DONE]\n\n");
            exchange.close();
        });

        long start = System.currentTimeMillis();
        String text = client.streamChat(Collections.singletonList(new AiMessage("user", "在吗")), d -> { });
        long cost = System.currentTimeMillis() - start;

        assertEquals("兜底", text);
        assertEquals(1, fastCalls.get());
        assertTrue(cost < 2500, "首帧预算 300ms，不该等到读超时才放弃，实际 " + cost + "ms");
    }

    @Test
    @DisplayName("BYOK 用户不降级：他的 Key 不能拿去请求我们的快模型端点")
    void chat_byokUser_neverFallsBack() {
        ReflectionTestUtils.setField(client, "fastFallbackEnabled", true);
        // 模拟用户自带 Key：ThreadLocal 里放一个带 apiKey 的用户
        com.mszlu.blog.dao.pojo.SysUser user = new com.mszlu.blog.dao.pojo.SysUser();
        user.setApiKey("user-own-key");
        com.mszlu.blog.utils.UserThreadLocal.put(user);
        try {
            String reply = client.chat(Collections.singletonList(new AiMessage("user", "在吗")), false, "main-model");
            assertEquals(null, reply, "BYOK 用户主模型失败就该失败，不能借用系统快模型");
            assertEquals(0, fastCalls.get(), "一次都不许打到快模型端点");
        } finally {
            com.mszlu.blog.utils.UserThreadLocal.remove();
        }
    }

    @Test
    @DisplayName("熔断器打开时仍试快模型：闸门是我们自己的，不代表另一家也不行")
    void chat_circuitOpen_stillTriesFastModel() {
        // 阈值 0：任何一次失败立刻熔断，省去凑连续失败的铺垫
        ReflectionTestUtils.setField(client, "circuitFailureThreshold", 0);
        replaceContext("/fast/chat/completions", exchange -> {
            fastCalls.incrementAndGet();
            reply(exchange, 429, "{\"error\":\"busy\"}");
        });
        List<AiMessage> messages = Collections.singletonList(new AiMessage("user", "在吗"));

        assertEquals(null, client.chat(messages, false, "main-model"), "两家都 429，只能失败");
        assertEquals(null, client.chat(messages, false, "main-model"), "熔断打开后依然失败");

        assertEquals(1, mainCalls.get(), "熔断打开后不该再打主模型");
        assertEquals(2, fastCalls.get(), "但每一轮都该给快模型一次机会");
    }

    @Test
    @DisplayName("首帧到了就不再受预算约束：慢但正常的流不会被 300ms 预算砍断")
    void stream_fastFirstFrame_slowBody_isNotCut() {
        useSlowMainHandler(exchange -> {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            write(exchange, "data: {\"choices\":[{\"delta\":{\"content\":\"慢\"}}]}\n\n");
            sleepQuietly(600);
            write(exchange, "data: {\"choices\":[{\"delta\":{\"content\":\"但是完整\"}}]}\n\n");
            exchange.close();
        });

        long start = System.currentTimeMillis();
        String text = client.streamChat(Collections.singletonList(new AiMessage("user", "在吗")), d -> { });
        long cost = System.currentTimeMillis() - start;

        assertEquals("慢但是完整", text);
        assertTrue(cost >= 550, "流必须跨过 300ms 首帧预算继续跑完，实际 " + cost + "ms");
        assertEquals(0, fastCalls.get(), "首帧正常到达就不该降级");
    }

    @Test
    @DisplayName("非流式读超时：模型名下线时上游会一直挂到超时，这时必须换家，不能直接判死")
    void chat_onReadTimeout_fallsBackToFastModel() {
        // 真实场景：配置里写了个已下线的模型名（如 glm-4.7-flash），上游既不报错也不回包，
        // 客户端只能干等到读超时。以前这里返回 failed（不可降级），降级通道等于摆设。
        ReflectionTestUtils.setField(client, "readTimeout", 600);
        client.init();
        useSlowMainHandler(exchange -> awaitRelease());

        long start = System.currentTimeMillis();
        String reply = client.chat(Collections.singletonList(new AiMessage("user", "在吗")), false, "main-model");
        long cost = System.currentTimeMillis() - start;

        assertEquals("来自快模型", reply, "超时之后必须由快模型接住");
        assertEquals(1, fastCalls.get());
        assertTrue(cost < 4000, "不该等到读超时翻倍才放弃，实际 " + cost + "ms");
    }

    @Test
    @DisplayName("非流式 5xx：对方自己炸了，一样换家重试")
    void chat_on5xx_fallsBackToFastModel() {
        replaceContext("/main/chat/completions", exchange -> {
            mainCalls.incrementAndGet();
            reply(exchange, 500, "{\"error\":\"boom\"}");
        });

        String reply = client.chat(Collections.singletonList(new AiMessage("user", "在吗")), false, "main-model");

        assertEquals("来自快模型", reply);
        assertEquals(1, fastCalls.get());
    }

    @Test
    @DisplayName("降级链按顺序试：主 429 -> 第一候选也 429 -> 第二个候选接住")
    void chat_fallbackChain_triesInOrder() {
        ReflectionTestUtils.setField(client, "fallbackModelsConfig", "chain-a,chain-b");
        replaceContext("/fast/chat/completions", exchange -> {
            fastCalls.incrementAndGet();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            // 第一个候选同样挤爆，第二个才有空
            if (body.contains("chain-b")) {
                reply(exchange, 200, "{\"choices\":[{\"message\":{\"content\":\"B接住\"}}]}");
            } else {
                reply(exchange, 429, "{\"error\":\"busy\"}");
            }
        });

        String reply = client.chat(Collections.singletonList(new AiMessage("user", "在吗")), false, "main-model");

        assertEquals("B接住", reply);
        assertEquals(2, fastCalls.get(), "两个候选都要被试过，且只试一次");
    }

    @Test
    @DisplayName("降级链全挂就老实返回 null，不能编一段假回复")
    void chat_fallbackChain_allFail_returnsNull() {
        ReflectionTestUtils.setField(client, "fallbackModelsConfig", "chain-a,chain-b");
        replaceContext("/fast/chat/completions", exchange -> {
            fastCalls.incrementAndGet();
            reply(exchange, 429, "{\"error\":\"busy\"}");
        });

        assertEquals(null, client.chat(Collections.singletonList(new AiMessage("user", "在吗")), false, "main-model"));
        assertEquals(2, fastCalls.get());
    }

    @Test
    @DisplayName("关思考只对 Qwen3 生效：GLM 的请求体里绝不能出现 enable_thinking")
    void disableThinking_appliesOnlyToMatchingModel() {
        ReflectionTestUtils.setField(client, "disableThinking", true);
        ReflectionTestUtils.setField(client, "disableThinkingModels", "Qwen3");
        ReflectionTestUtils.setField(client, "fallbackModelsConfig", "Qwen/Qwen3-8B");
        List<String> mainBodies = new ArrayList<>();
        List<String> fastBodies = new ArrayList<>();
        replaceContext("/main/chat/completions", exchange -> {
            mainBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(exchange, 429, "{\"error\":{\"code\":\"1305\",\"message\":\"访问量过大\"}}");
        });
        replaceContext("/fast/chat/completions", exchange -> {
            fastBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(exchange, 200, "{\"choices\":[{\"message\":{\"content\":\"qwen3 接住\"}}]}");
        });

        String reply = client.chat(Collections.singletonList(new AiMessage("user", "在吗")), false, "glm-4.7-flash");

        assertEquals("qwen3 接住", reply);
        assertTrue(mainBodies.get(0).indexOf("enable_thinking") < 0,
                "GLM 走 thinking:{type:disabled}，多塞这个字段可能直接 400");
        assertTrue(fastBodies.get(0).indexOf("enable_thinking") >= 0,
                "Qwen3 不关思考会把 max_tokens 烧在 reasoning 上");
    }

    @Test
    @DisplayName("降级轮换短人设，并且把「这条是备胎答的」告诉调用方")
    void chatDetailed_onFallback_usesCompactMessagesAndFlagsDegraded() {
        List<String> fastBodies = new ArrayList<>();
        replaceContext("/fast/chat/completions", exchange -> {
            fastCalls.incrementAndGet();
            fastBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            reply(exchange, 200, "{\"choices\":[{\"message\":{\"content\":\"备胎答的\"}}]}");
        });
        List<AiMessage> full = List.of(new AiMessage("system", "FULL-PERSONA"), new AiMessage("user", "你好"));
        List<AiMessage> compact = List.of(new AiMessage("system", "COMPACT-PERSONA"), new AiMessage("user", "你好"));

        AiClient.AiReply reply = client.chatDetailed(full, compact, false, "main-model", null, 0);

        assertEquals("备胎答的", reply.content);
        assertTrue(reply.degraded, "降级必须能被上层拿到，否则用户以为是人设崩了");
        assertEquals("fast-model", reply.model, "要能说出这条到底是谁答的");
        assertTrue(fastBodies.get(0).contains("COMPACT-PERSONA"), "降级轮必须换成短人设");
        assertFalse(fastBodies.get(0).contains("FULL-PERSONA"), "完整人设不能继续喂给小模型");
    }

    @Test
    @DisplayName("主模型正常时不算降级，也不会白打一次快模型端点")
    void chatDetailed_onSuccess_notDegraded() {
        replaceContext("/main/chat/completions", exchange -> {
            mainCalls.incrementAndGet();
            reply(exchange, 200, "{\"choices\":[{\"message\":{\"content\":\"主模型答的\"}}]}");
        });

        AiClient.AiReply reply = client.chatDetailed(
                List.of(new AiMessage("user", "你好")), null, false, "main-model", null, 0);

        assertEquals("主模型答的", reply.content);
        assertFalse(reply.degraded, "正常回复不该带降级标记");
        assertEquals(0, fastCalls.get());
    }

    @Test
    @DisplayName("chatQuick 用短预算：上游挂住时 9s 档位立刻换家，不等默认 30s")
    void chatQuick_usesQuickBudget_notDefaultReadTimeout() {
        // 默认读超时给足 3s，短预算压到 400ms：若代码没走 quick 档，耗时会 >= 3s
        ReflectionTestUtils.setField(client, "quickBudgetMs", 400);
        ReflectionTestUtils.setField(client, "readTimeout", 3000);
        client.init();
        useSlowMainHandler(exchange -> awaitRelease());

        long start = System.currentTimeMillis();
        String reply = client.chatQuick(
                Collections.singletonList(new AiMessage("user", "在吗")), false, "main-model", null);
        long cost = System.currentTimeMillis() - start;

        assertEquals("来自快模型", reply, "短预算超时后必须由备选接住");
        assertTrue(cost < 2000, "应该按 400ms 预算放弃，实际 " + cost + "ms");
    }

    @Test
    @DisplayName("超时不原地重试：排队时重试同一家只是把 30s 变成 60s")
    void chat_onTimeout_doesNotRetrySameModel() {
        ReflectionTestUtils.setField(client, "maxRetries", 2);
        ReflectionTestUtils.setField(client, "quickBudgetMs", 400);
        client.init();
        useSlowMainHandler(exchange -> awaitRelease());

        String reply = client.chatQuick(
                Collections.singletonList(new AiMessage("user", "在吗")), false, "main-model", null);

        assertEquals("来自快模型", reply);
        assertEquals(1, mainCalls.get(), "超时后不许再打同一个模型，重试次数只留给 5xx");
    }

    @Test
    @DisplayName("5xx 仍然原地重试：对方可能只是瞬断")
    void chat_on5xx_stillRetriesSameModel() {
        ReflectionTestUtils.setField(client, "maxRetries", 2);
        client.init();
        replaceContext("/main/chat/completions", exchange -> {
            mainCalls.incrementAndGet();
            reply(exchange, 500, "{\"error\":\"boom\"}");
        });

        client.chat(Collections.singletonList(new AiMessage("user", "在吗")), false, "main-model");

        assertEquals(3, mainCalls.get(), "maxRetries=2 表示总共试 3 次");
    }

    @Test
    @DisplayName("同一句话 embed 两次只打一次网络：一轮对话里 getRelevant 与 searchContext 会各问一次")
    void embed_sameTextTwice_hitsCache() {
        AtomicInteger embedCalls = new AtomicInteger();
        replaceContext("/embed/embeddings", exchange -> {
            embedCalls.incrementAndGet();
            reply(exchange, 200, "{\"data\":[{\"embedding\":[0.1,0.2,0.3]}]}");
        });
        ReflectionTestUtils.setField(client, "baseUrl",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/embed");
        ReflectionTestUtils.setField(client, "embedBaseUrl", "");
        ReflectionTestUtils.setField(client, "embedCacheSize", 16);
        ReflectionTestUtils.setField(client, "embedCacheTtlMs", 60_000L);
        client.init();

        long hits0 = client.embedCacheHits();
        float[] first = client.embed("今天又爬到山腰就停了", null);
        // 空白差异必须归一化掉，否则缓存形同虚设
        float[] second = client.embed("  今天又爬到山腰就停了  ", null);

        assertEquals(3, first.length);
        assertEquals(1, embedCalls.get(), "第二次必须命中缓存，不能重复打网络");
        assertEquals(1, client.embedCacheHits() - hits0, "命中计数要能读出来供排障");
        assertEquals(first[0], second[0], 1e-6);
    }

    private void useSlowMainHandler(com.sun.net.httpserver.HttpHandler handler) {
        replaceContext("/main/chat/completions", exchange -> {
            mainCalls.incrementAndGet();
            handler.handle(exchange);
        });
    }

    /** 同一路径重复 createContext 的行为不确定，统一先摘再挂；不存在时 removeContext 会抛，忽略即可 */
    private void replaceContext(String path, com.sun.net.httpserver.HttpHandler handler) {
        try {
            server.removeContext(path);
        } catch (IllegalArgumentException notThere) {
            // 首次挂载，本来就没有
        }
        server.createContext(path, handler);
    }

    private void awaitRelease() {
        try {
            release.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void write(HttpExchange exchange, String frame) throws IOException {
        exchange.getResponseBody().write(frame.getBytes(StandardCharsets.UTF_8));
        exchange.getResponseBody().flush();
    }
}
