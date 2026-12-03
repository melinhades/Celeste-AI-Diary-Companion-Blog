package com.mszlu.blog.service.ai;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.mszlu.blog.dao.pojo.SysUser;
import com.mszlu.blog.utils.UserThreadLocal;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import jakarta.annotation.PostConstruct;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * AI 客户端 —— 支持用户自定义 API Key 路由
 *
 * Key 选择优先级（resolveKey）：
 *   1. UserThreadLocal 中的 SysUser.apiKey（零 DB 开销，主路径）
 *   2. BaseMapper.selectById 查到的 SysUser.apiKey（异步/无 ThreadLocal 场景的 fallback）
 *   3. application-prod.yml 中的 ai.api-key（系统默认）
 *
 * 熔断粒度：全局（consecutiveFailures / circuitState）。
 *   —— 402（余额不足）按当前 key 区分提示：用户 key 提示"你的 API Key"，系统 key 提示"AI 服务"
 *   —— 429（上游限流）计入全局熔断，但「降级到快模型」那一轮绕过闸门：
 *      限流意味着"这家现在不给算"，不是业务坏了，换一家往往立刻就能回
 *
 * 向后兼容：所有现有 chat() / streamChat() / embed() 签名保持不变，
 *   内部自动从 UserThreadLocal 取 userId → resolveKey 选 key。
 */
@Component
@Slf4j
public class AiClient {

    @Value("${ai.base-url:https://api.siliconflow.cn/v1}")
    private String baseUrl;

    /** 系统默认 Key（application-prod.yml）。用户 apiKey 为空时回退 */
    @Value("${ai.api-key:}")
    private String apiKey;

    /** 是否允许用户自定义端点指向本机/内网（默认 false 防 SSRF；本地 Ollama 可在 dev 打开） */
    @Value("${ai.allow-private-base-url:false}")
    private boolean allowPrivateBaseUrl;

    /** 独立 embedding 服务地址；未配置时回落 ai.base-url，保证换对话服务商不影响 RAG */
    @Value("${ai.embed-base-url:}")
    private String embedBaseUrl;

    /** 独立 embedding 服务 Key；未配置时保持原有 Key 选择逻辑（用户 Key → 系统 Key） */
    @Value("${ai.embed-api-key:}")
    private String embedApiKey;

    /**
     * 快模型独立服务地址；为空则回落 ai.base-url。
     * 只在本次请求的 model 等于 ai.fast-model 时生效；流式与 embedding 不走这条路由。
     */
    @Value("${ai.fast-base-url:}")
    private String fastBaseUrl;

    /**
     * 快模型独立服务 Key；为空则回落系统主 Key（ai.api-key）。
     * 注意：BYOK 用户的 Key 属于用户自己的服务商，不能拿去请求快模型端点。
     */
    @Value("${ai.fast-api-key:}")
    private String fastApiKey;

    @Value("${ai.model:THUDM/GLM-4-9B-0414}")
    private String model;

    /** 前处理快模型：情绪提取/意图分类不需要强推理，用小模型省延迟 */
    @Value("${ai.fast-model:Qwen/Qwen2.5-7B-Instruct}")
    private String fastModel;

    public String getFastModel() { return fastModel; }

    /**
     * 辅助调用（插话判定、主持人、摘要、评审等）该用的模型。
     * <p>
     * 只有在配了独立快模型端点时才返回 fast-model：否则 fast-model 的名字会被发到主端点，
     * 而主端点上通常没有这个模型（例如主端点是智谱、fast-model 是 Qwen），直接 400。
     * 主模型与快模型本来就相同时（单模型零配置）也直接返回主模型，省掉一次无意义的路由判断。
     */
    public String fastModelOrMain() {
        if (fastBaseUrl == null || fastBaseUrl.trim().isEmpty()) {
            return model;
        }
        if (fastModel == null || fastModel.trim().isEmpty() || fastModel.equals(model)) {
            return model;
        }
        return fastModel;
    }

    /** 当前是否真的启用了独立快模型（与主模型不同端点/模型） */
    public boolean fastModelEnabled() {
        return !fastModelOrMain().equals(model);
    }

    /** 主模型名：供需要在异步线程中显式传 userId 的调用方保持原模型语义 */
    public String getModel() { return model; }

    @Value("${ai.embedding-model:BAAI/bge-m3}")
    private String embeddingModel;

    /** 查询向量缓存容量（条）。<=0 关闭缓存 */
    @Value("${ai.embed.cache-size:256}")
    private int embedCacheSize;

    /** 查询向量缓存存活时间（毫秒）。默认 10 分钟 */
    @Value("${ai.embed.cache-ttl-ms:600000}")
    private long embedCacheTtlMs;

    /** 连接超时（毫秒） */
    @Value("${ai.connect-timeout:10000}")
    private int connectTimeout;

    /** 读超时（毫秒）：AI 生成慢，但超过 30s 视为异常，避免拖垮线程池 */
    @Value("${ai.read-timeout:30000}")
    private int readTimeout;

    /**
     * 短响应调用的单次预算（毫秒）。见 {@link #chatQuick}。
     * 0 或负数表示关闭分档（退回 readTimeout）。
     */
    @Value("${ai.chat.quick-budget-ms:9000}")
    private int quickBudgetMs;

    /**
     * 长文生成的单次预算（毫秒）。见 {@link #chatLong}。
     * 实测 600 字中文在 Qwen3-8B 上 37-45s，30s 会误杀。
     */
    @Value("${ai.chat.long-budget-ms:120000}")
    private int longBudgetMs;

    /** 失败重试次数（不含首次调用），仅对网络异常/超时/5xx 重试，4xx 不重试 */
    @Value("${ai.max-retries:1}")
    private int maxRetries;

    /** 连续失败多少次后熔断 */
    @Value("${ai.circuit.failure-threshold:5}")
    private int circuitFailureThreshold;

    /** 熔断打开持续时间（毫秒），期间快速失败，过后放一个试探请求 */
    @Value("${ai.circuit.open-duration:30000}")
    private long circuitOpenDurationMs;

    private RestTemplate restTemplate;

    /** 短响应预算专用：读超时 = ai.chat.quick-budget-ms */
    private RestTemplate restTemplateQuick;

    /** 长文预算专用：读超时 = ai.chat.long-budget-ms */
    private RestTemplate restTemplateLong;

    /** 全局两次 AI 请求的最小间隔（毫秒），防止触发上游限流（429） */
    @Value("${ai.min-interval-ms:800}")
    private long minIntervalMs;

    /** 429 限流时的重试次数与退避基数（毫秒） */
    @Value("${ai.rate-limit.retries:3}")
    private int rateLimitRetries;

    @Value("${ai.rate-limit.backoff-ms:2000}")
    private long rateLimitBackoffMs;

    /**
     * 首帧看门狗：上游接受请求后迟迟不吐第一个 token（限流风暴时实测排到过 3 秒、极端几十秒），
     * 超过这个时间还没有任何增量，就掐掉这条流改走快模型——比让用户盯着"正在输入"强。
     * 0 表示关闭看门狗。
     */
    @Value("${ai.stream.first-frame-timeout-ms:8000}")
    private int firstFrameTimeoutMs;

    /**
     * 429 / 首帧超时时是否允许降级到快模型。
     * BYOK 用户永远不降级：他的 Key 属于他自己的服务商，拿去请求我们配的快模型端点是越权。
     */
    @Value("${ai.fallback.fast-on-429:true}")
    private boolean fastFallbackEnabled;

    /**
     * 关掉推理模型的思考过程（Qwen3 / 星辰 这类默认先写 reasoning_content 的模型）。
     * 思考会消耗 max_tokens，而圆桌发言这类场景 max_tokens 只有几十，
     * 一旦被思考吃光，content 就是空的。默认关（false）不影响非推理模型。
     */
    @Value("${ai.disable-thinking:false}")
    private boolean disableThinking;

    /**
     * 需要关思考的模型关键字（逗号分隔，子串匹配），默认 Qwen3。
     * <p>
     * 不能对所有模型统统加 enable_thinking：降级链跨服务商时，GLM 不认这个字段，
     * 而 Qwen3 不关就会把 max_tokens 全烧在 reasoning_content 上、正文回来是空的。
     */
    @Value("${ai.disable-thinking-models:Qwen3}")
    private String disableThinkingModels;

    /**
     * 降级链：主模型失败后按顺序尝试的模型，逗号分隔，全部走 fast 端点（同一家服务商）。
     * 例：Qwen/Qwen3.8-27B,Qwen/Qwen2.5-7B-Instruct
     * 留空则回落成单个 ai.fast-model，保持旧行为。
     */
    @Value("${ai.fallback-models:}")
    private String fallbackModelsConfig;

    private final AtomicLong lastRequestAt = new AtomicLong(0);

    /** 系统 Key 是否可用（空/占位符 = 不可用） */
    private volatile boolean configured = true;

    /** 当前 resolveKey 解析的 Key 来源类型 —— 用于 402 区分提示文案 */
    public enum KeySource { SYSTEM, USER }

    /**
     * 用户/系统 Key 选择
     * @param explicitUserId 显式 userId（异步场景，ThreadLocal 取不到时用）
     * @return 解析后的 API Key；系统 apiKey 未配置时返回 null
     */
    private String resolveKey(String explicitUserId) {
        // 1. 优先从 UserThreadLocal 取当前登录用户的 apiKey（零 DB 开销）
        SysUser u = UserThreadLocal.get();
        if (u != null && isKeyValid(u.getApiKey())) return u.getApiKey().trim();

        // 2. explicitUserId 有值但 ThreadLocal 没 → DB fallback（少数异步/无上下文场景）
        if (explicitUserId != null && !explicitUserId.isEmpty() && userMapper != null) {
            SysUser db = userMapper.selectById(explicitUserId);
            if (db != null && isKeyValid(db.getApiKey())) return db.getApiKey().trim();
        }

        // 3. 回系统默认
        return isKeyValid(apiKey) ? apiKey : null;
    }

    /** 判断 resolveKey 解析出的 Key 是用户的还是系统的 —— 用于 402 区分提示 */
    private KeySource currentKeySource(String resolvedKey, String explicitUserId) {
        SysUser u = UserThreadLocal.get();
        if (u != null && isKeyValid(u.getApiKey()) && u.getApiKey().trim().equals(resolvedKey)) {
            return KeySource.USER;
        }
        if (explicitUserId != null && !explicitUserId.isEmpty() && userMapper != null) {
            SysUser db = userMapper.selectById(explicitUserId);
            if (db != null && isKeyValid(db.getApiKey()) && db.getApiKey().trim().equals(resolvedKey)) {
                return KeySource.USER;
            }
        }
        return KeySource.SYSTEM;
    }

    private boolean isKeyValid(String k) { return k != null && !k.trim().isEmpty() && !k.trim().startsWith("your"); }

    /** 取当前上下文用户（ThreadLocal 优先，异步场景回退 DB） */
    private SysUser userOf(String explicitUserId) {
        SysUser u = UserThreadLocal.get();
        if (u != null) return u;
        if (explicitUserId != null && !explicitUserId.isEmpty() && userMapper != null) {
            return userMapper.selectById(explicitUserId);
        }
        return null;
    }

    /**
     * 当前解析出的 Key 是否是「DeepSeek 服务商的用户自定义 Key」。
     * 是 → 本次请求改走 DeepSeek 官方端点与 deepseek-chat 模型。
     */
    private boolean isDeepseekUser(String resolvedKey, String explicitUserId) {
        if (resolvedKey == null) return false;
        SysUser u = userOf(explicitUserId);
        return u != null
                && isKeyValid(u.getApiKey())
                && u.getApiKey().trim().equals(resolvedKey)
                && "deepseek".equalsIgnoreCase(u.getApiProvider());
    }

    /** 按用户服务商选择 chat 端点 */
    private String chatBaseOf(String resolvedKey, String explicitUserId) {
        SysUser u = userOf(explicitUserId);
        if (isUserKey(u, resolvedKey)) {
            String custom = sanitizeBaseUrl(u.getApiBaseUrl());
            if (custom != null) return custom;
            if ("deepseek".equalsIgnoreCase(u.getApiProvider())) return DEEPSEEK_BASE_URL;
        }
        return baseUrl;
    }

    /** 按用户服务商选择 chat 模型（DeepSeek 只有一个对话模型，忽略入参） */
    private String chatModelOf(String resolvedKey, String explicitUserId, String requested) {
        SysUser u = userOf(explicitUserId);
        if (isUserKey(u, resolvedKey)) {
            if ("deepseek".equalsIgnoreCase(u.getApiProvider())) return DEEPSEEK_MODEL;
            String own = u.getApiModel();
            if (own != null && !own.trim().isEmpty()) return own.trim();
        }
        return requested;
    }

    /** resolvedKey 是否就是该用户自己配置的 Key */
    private boolean isUserKey(SysUser u, String resolvedKey) {
        return u != null && resolvedKey != null
                && isKeyValid(u.getApiKey())
                && u.getApiKey().trim().equals(resolvedKey);
    }

    /**
     * 校验并规整用户填写的 OpenAI 兼容端点。
     * 只接受 http(s)://host[/path]，不允许携带账号密码或 fragment；
     * 默认拒绝本机/内网地址（SSRF），可用 ai.allow-private-base-url=true 放开。
     * @return 规整后的地址（去掉尾部 /）；不合法返回 null
     */
    public String sanitizeBaseUrl(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 255) return null;
        if (!s.startsWith("https://") && !s.startsWith("http://")) return null;
        try {
            URI u = URI.create(s);
            String host = u.getHost();
            if (host == null || host.isEmpty()) return null;
            if (u.getUserInfo() != null || u.getFragment() != null) return null;
            if (!allowPrivateBaseUrl && isPrivateHost(host)) return null;
            while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
            return s;
        } catch (Exception e) {
            return null;
        }
    }

    private boolean isPrivateHost(String host) {
        String h = host.toLowerCase();
        if ("localhost".equals(h) || h.endsWith(".localhost")) return true;
        if ("0.0.0.0".equals(h) || "::1".equals(h) || h.startsWith("127.")) return true;
        if (h.startsWith("10.") || h.startsWith("192.168.") || h.startsWith("169.254.")) return true;
        if (h.startsWith("172.")) {
            String[] p = h.split("\\.");
            if (p.length == 4) {
                try {
                    int n = Integer.parseInt(p[1]);
                    if (n >= 16 && n <= 31) return true;
                } catch (NumberFormatException ignored) {
                    // 非 IPv4 形态，交给下方的 IPv6 判断
                }
            }
        }
        return h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80:");
    }

    @Autowired(required = false)
    private BaseMapper<SysUser> userMapper;

    /** AI 流程追踪：只写不读，失败不影响业务 */
    @Autowired(required = false)
    private AiTraceRecorder aiTraceRecorder;

    /** Prompt 评测记录：默认关闭（ai.eval.dir 为空），只写文件，失败不影响业务 */
    @Autowired(required = false)
    private PromptEvalRecorder promptEvalRecorder;

    /**
     * 对指定用户是否有可用 Key（用户自定义 or 系统默认）
     */
    public boolean isConfigured(String userId) {
        return resolveKey(userId) != null;
    }

    /** 系统 Key 是否可用（向后兼容，不含用户 Key 检查） */
    public boolean isConfigured() {
        return configured || resolveKey(null) != null;
    }

    /** DeepSeek 官方端点：Key 在默认端点（SiliconFlow）无效时，测试接口兜底再试一次 */
    private static final String DEEPSEEK_BASE_URL = "https://api.deepseek.com/v1";
    private static final String DEEPSEEK_MODEL = "deepseek-chat";

    /** Key 探测结果：provider 为通过验证的服务商（siliconflow/deepseek），error 为面向用户的失败原因 */
    public static class KeyProbe {
        public final String provider;
        public final String error;
        KeyProbe(String provider, String error) { this.provider = provider; this.error = error; }
    }

    /**
     * 探测 Key 属于哪个服务商：先试默认端点（SiliconFlow），无效/不匹配再试 DeepSeek。
     * 安装与保存自定义 Key 时共用，探测出的 provider 会随 Key 一起落库。
     */
    public KeyProbe probeKey(String key) {
        return probeKey(key, null);
    }

    /**
     * 探测 Key + 可选自定义端点是否可用。
     * 自定义端点只做 GET /models 探测（不猜模型名）；未填端点时沿用旧逻辑自动识别 SiliconFlow / DeepSeek。
     */
    public KeyProbe probeKey(String key, String rawBaseUrl) {
        String k = key == null ? "" : key.trim();
        if (!isKeyValid(k)) return new KeyProbe(null, "请填入有效的 API Key");

        boolean hasCustom = rawBaseUrl != null && !rawBaseUrl.trim().isEmpty();
        String custom = sanitizeBaseUrl(rawBaseUrl);
        if (hasCustom && custom == null) {
            return new KeyProbe(null, "自定义地址不合法：只支持 http(s)://，且不能指向本机或内网");
        }
        if (custom != null) {
            String err = probeModels(custom, k);
            return err == null ? new KeyProbe("custom", null) : new KeyProbe(null, err);
        }

        String err = tryKey(baseUrl, model, k);
        if (err == null) return new KeyProbe("siliconflow", null);
        if (err.contains("无效或无权限") || err.contains("是否匹配")) {
            String err2 = tryKey(DEEPSEEK_BASE_URL, DEEPSEEK_MODEL, k);
            if (err2 == null) return new KeyProbe("deepseek", null);
            return new KeyProbe(null, err2);
        }
        return new KeyProbe(null, err);
    }

    /** GET {base}/models 探测端点；返回 null = 通过 */
    private String probeModels(String base, String key) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(key);
        try {
            ResponseEntity<String> resp = restTemplate.exchange(
                    base + "/models", org.springframework.http.HttpMethod.GET, new HttpEntity<>(headers), String.class);
            JSONObject json = JSON.parseObject(resp.getBody());
            JSONArray data = json == null ? null : json.getJSONArray("data");
            if (data == null) return "端点未返回模型列表，请确认地址是否为 OpenAI 兼容的 /v1";
            return null;
        } catch (HttpClientErrorException e) {
            int status = e.getStatusCode().value();
            if (status == 401 || status == 403) return "API Key 无效或无权限";
            if (status == 404) return "端点不存在，请检查 Base URL 是否包含正确的 /v1 路径";
            if (status == 429) return "上游限流，请稍后重试";
            return "AI 服务调用失败（HTTP " + status + "）";
        } catch (HttpServerErrorException e) {
            return "AI 服务暂时不可用（HTTP " + e.getStatusCode().value() + "）";
        } catch (Exception e) {
            return "无法连接该端点： " + e.getMessage();
        }
    }

    /** 用指定模型对 Key 做最小 chat 探测（安装成功后“测试所选模型”用），返回 null = 通过 */
    public String testKeyModel(String key, String provider, String model) {
        return testKeyModel(key, provider, model, null);
    }

    /** 带自定义端点的模型探测：custom 优先，其次 deepseek，最后系统默认端点 */
    public String testKeyModel(String key, String provider, String model, String rawBaseUrl) {
        String k = key == null ? "" : key.trim();
        if (!isKeyValid(k)) return "请填入有效的 API Key";
        String m = model == null ? "" : model.trim();
        if (m.isEmpty()) return "请先选择模型";
        boolean hasCustom = rawBaseUrl != null && !rawBaseUrl.trim().isEmpty();
        String custom = sanitizeBaseUrl(rawBaseUrl);
        if (hasCustom && custom == null) return "自定义地址不合法：只支持 http(s)://，且不能指向本机或内网";
        String base = custom != null ? custom
                : ("deepseek".equalsIgnoreCase(provider) ? DEEPSEEK_BASE_URL : baseUrl);
        return tryKey(base, m, k);
    }

    /** 非对话类模型的 id 特征（SiliconFlow /models 返回全量，需剔除） */
    private static final List<String> NON_CHAT_HINTS = java.util.Arrays.asList(
            "embed", "bge", "rerank", "whisper", "tts", "speech", "audio",
            "clip", "flux", "stable", "image", "video", "moderation", "dall");

    /**
     * 列出该 Key 在对应服务商可用的对话模型（安装成功后让用户挑选）。
     * SiliconFlow 走 ?type=text&sub_type=chat 过滤；DeepSeek 只有对话模型，全量返回。
     * 失败返回空列表（调用方降级：跳过选择直接进主页）。
     */
    public List<String> listModels(String key, String provider) {
        return listModels(key, provider, null);
    }

    /**
     * 列出该 Key 在对应端点可用的对话模型（安装成功后让用户挑选）。
     * 自定义端点直接 GET /models；SiliconFlow 走 ?type=text&sub_type=chat 过滤；DeepSeek 全量。
     * 失败返回空列表（调用方降级：跳过选择直接进主页）。
     */
    public List<String> listModels(String key, String provider, String rawBaseUrl) {
        List<String> out = new java.util.ArrayList<>();
        if (!isKeyValid(key)) return out;
        boolean deepseek = "deepseek".equalsIgnoreCase(provider);
        String custom = sanitizeBaseUrl(rawBaseUrl);
        boolean customEndpoint = custom != null;
        String base = customEndpoint ? custom : (deepseek ? DEEPSEEK_BASE_URL : baseUrl);
        String url = base + "/models";
        if (!deepseek && !customEndpoint) url += "?type=text&sub_type=chat";
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(key.trim());
        try {
            ResponseEntity<String> resp = restTemplate.exchange(
                    url, org.springframework.http.HttpMethod.GET, new HttpEntity<>(headers), String.class);
            JSONObject json = JSON.parseObject(resp.getBody());
            JSONArray data = json == null ? null : json.getJSONArray("data");
            if (data == null) return out;
            for (int i = 0; i < data.size() && out.size() < 60; i++) {
                String id = data.getJSONObject(i).getString("id");
                if (id == null || id.isEmpty()) continue;
                if (!deepseek && looksNonChat(id)) continue;
                out.add(id);
            }
        } catch (Exception e) {
            log.warn("拉取模型列表失败: {}", e.getMessage());
        }
        return out;
    }

    private boolean looksNonChat(String id) {
        String s = id.toLowerCase();
        for (String h : NON_CHAT_HINTS) {
            if (s.contains(h)) return true;
        }
        return false;
    }

    /** 对指定端点发一次最小 chat 请求；返回 null = 通过，否则为可直接展示的中文错误 */
    private String tryKey(String base, String testModel, String k) {
        JSONObject body = new JSONObject();
        body.put("model", testModel);
        JSONArray messages = new JSONArray();
        JSONObject message = new JSONObject();
        message.put("role", "user");
        message.put("content", "ping");
        messages.add(message);
        body.put("messages", messages);
        body.put("max_tokens", 1);
        body.put("temperature", 0);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(k);

        try {
            ResponseEntity<String> response = restTemplate.postForEntity(
                    base + "/chat/completions",
                    new HttpEntity<>(body.toJSONString(), headers),
                    String.class);
            JSONObject json = JSON.parseObject(response.getBody());
            JSONArray choices = json == null ? null : json.getJSONArray("choices");
            if (choices == null || choices.isEmpty()) {
                return "AI 服务返回异常响应";
            }
            return null;
        } catch (HttpClientErrorException e) {
            int status = e.getStatusCode().value();
            if (status == 401 || status == 403) return "API Key 无效或无权限";
            if (status == 402) return "API Key 余额不足";
            if (status == 404) return "当前服务商不支持模型 " + testModel;
            if (status == 429) return "上游限流，请稍后重试";
            if (status == 400) return "请求被拒绝，请确认 Key 与服务商是否匹配";
            return "AI 服务调用失败（HTTP " + status + "）";
        } catch (HttpServerErrorException e) {
            return "AI 服务暂时不可用（HTTP " + e.getStatusCode().value() + "）";
        } catch (ResourceAccessException e) {
            return "无法连接 AI 服务，请检查网络或服务地址";
        } catch (Exception e) {
            log.warn("API Key 测试失败: {}", e.getMessage());
            return "测试失败，请稍后重试";
        }
    }

    /** 全局限速：保证任意两次请求间隔 >= minIntervalMs */
    private void throttle() {
        long now = System.currentTimeMillis();
        long prev = lastRequestAt.get();
        long wait = prev + minIntervalMs - now;
        if (wait > 0) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        lastRequestAt.set(System.currentTimeMillis());
    }

    @PostConstruct
    public void init() {
        // 普通请求与流式共用一个 java.net.http.HttpClient。
        // 注意（实测结论，别再按「省握手」解释这个改动）：
        //   HttpURLConnection 自带 JVM 级 keep-alive 缓存，串行调用本来就会复用连接
        //   （AiPathPerfTest 实测：10 次 POST 改前改后都是 1 条 TCP 连接）。
        // 换它的真实理由：HttpURLConnection 的空闲回收与每目标连接数上限（默认 5）不受控，
        // 并发时容易被动新建连接；JDK 客户端有明确的池与超时语义，且与流式走同一套，
        // 排查「到底连了几条」时只需要看一处。
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient());
        factory.setReadTimeout(Duration.ofMillis(readTimeout));
        this.restTemplate = new RestTemplate(factory);

        // 短响应预算（chatQuick）：聊天回复、圆桌开场/插话/评分、情绪意图抽取这类调用，
        // 正常 1-3s 就该回。给 30s 等于替上游排队买单——上游排队时 request 会一直挂到读超时，
        // 用户看到的就是「发了消息，半天没动静」，然后才降级。9s 足够覆盖慢但可用的上游。
        JdkClientHttpRequestFactory quickFactory = new JdkClientHttpRequestFactory(httpClient());
        quickFactory.setReadTimeout(Duration.ofMillis(quickBudgetMs));
        this.restTemplateQuick = new RestTemplate(quickFactory);

        // 长文预算（chatLong）：文章生成实测 37-45s，用默认 30s 会先超时再重试，长文直接失败
        JdkClientHttpRequestFactory longFactory = new JdkClientHttpRequestFactory(httpClient());
        longFactory.setReadTimeout(Duration.ofMillis(longBudgetMs));
        this.restTemplateLong = new RestTemplate(longFactory);

        // 启动时校验系统密钥：缺省值/空值/粘贴带空白都会导致上游 401，这里提前暴露并跳过上游请求
        String key = apiKey == null ? "" : apiKey.trim();
        this.apiKey = key;
        this.configured = !key.isEmpty() && !key.startsWith("your");
        if (!configured) {
            log.warn("系统 AI_API_KEY 未配置或仍为占位符；登录用户若在 sys_user.api_key 填入自定义 Key 仍可使用");
        }
    }

    // ================= 简单熔断器（CLOSED / OPEN / HALF_OPEN） =================
    private enum CircuitState { CLOSED, OPEN, HALF_OPEN }

    private volatile CircuitState circuitState = CircuitState.CLOSED;
    private volatile long openedAt = 0;
    private final AtomicInteger consecutiveFailures = new AtomicInteger(0);

    /** 是否放行本次请求：OPEN 期间快速失败；冷却结束后放一个试探请求进入 HALF_OPEN */
    private boolean tryAcquire() {
        if (circuitState == CircuitState.CLOSED) return true;
        if (circuitState == CircuitState.HALF_OPEN) return false;
        if (System.currentTimeMillis() - openedAt >= circuitOpenDurationMs) {
            circuitState = CircuitState.HALF_OPEN;
            log.warn("AI 熔断器进入半开状态，放行一个试探请求");
            return true;
        }
        return false;
    }

    private void onSuccess() {
        if (circuitState != CircuitState.CLOSED || consecutiveFailures.get() > 0) {
            log.info("AI 调用恢复，熔断器关闭");
        }
        consecutiveFailures.set(0);
        circuitState = CircuitState.CLOSED;
    }

    private void onFailure() {
        if (circuitState == CircuitState.HALF_OPEN) {
            circuitState = CircuitState.OPEN;
            openedAt = System.currentTimeMillis();
            log.warn("试探请求仍失败，AI 熔断器重新打开 {}ms", circuitOpenDurationMs);
            return;
        }
        int n = consecutiveFailures.incrementAndGet();
        if (circuitState == CircuitState.CLOSED && n >= circuitFailureThreshold) {
            circuitState = CircuitState.OPEN;
            openedAt = System.currentTimeMillis();
            log.warn("AI 连续失败 {} 次，熔断器打开 {}ms，期间快速失败", n, circuitOpenDurationMs);
        }
    }

    /** 熔断器当前状态：CLOSED / OPEN / HALF_OPEN，供健康检查与监控使用 */
    public String circuitState() {
        return circuitState.name();
    }

    /** 连续失败次数，熔断打开后达到阈值，恢复成功后归零 */
    public int consecutiveFailures() {
        return consecutiveFailures.get();
    }

    /** 触发熔断的连续失败阈值 */
    public int circuitFailureThreshold() {
        return circuitFailureThreshold;
    }

    // ================= chat —— 公开签名不变，内部自动 resolveKey =================

    public String chat(List<AiMessage> messages, boolean jsonMode) {
        return chat(messages, jsonMode, this.model);
    }

    /** 带自定义模型的 chat：前处理（情绪/意图）用快模型，主回复用主模型 */
    public String chat(List<AiMessage> messages, boolean jsonMode, String model) {
        return chat(messages, jsonMode, model, null);
    }

    /** 显式 userId 版本（异步场景 / ThreadLocal 拿不到时使用） */
    public String chat(List<AiMessage> messages, boolean jsonMode, String model, String userId) {
        return chat(messages, jsonMode, model, userId, 0);
    }

    /**
     * 带输出上限的版本：maxTokens > 0 时透传 max_tokens。
     * 圆桌这类高频短发言必须限长——提示词写"不超过 60 字"模型不保证遵守，
     * 一旦放开就是单条几百字，既拖慢节奏也浪费配额。
     */
    public String chat(List<AiMessage> messages, boolean jsonMode, String model, String userId, int maxTokens) {
        return chatDetailed(messages, null, jsonMode, model, userId, maxTokens).content;
    }

    /**
     * 短响应调用的预算档位。
     *
     * <p>为什么需要分档：`ai.read-timeout` 一个数字同时服务了「回一句话」和「写一千字」，
     * 结果必然一边太松一边太紧。上游排队时短调用会陪着干等 30s 才降级；
     * 而 600 字文章实测 45s，30s 又把它误杀。
     * 预算应该跟着**调用意图**走，不跟着全局配置走。
     */
    public enum Budget {
        /** 默认：沿用 ai.read-timeout */
        DEFAULT,
        /** 短响应：聊天回复、圆桌开场/插话/评分、情绪意图抽取。预算 ai.chat.quick-budget-ms（默认 9s） */
        QUICK,
        /** 长文：文章生成、长摘要。预算 ai.chat.long-budget-ms（默认 120s） */
        LONG
    }

    /**
     * 短响应调用：单次尝试超过 quick-budget 就当作「这家不给算」，直接进降级链。
     *
     * <p>典型收益：主模型排队时，写日记/写作页的聊天回复从「30s + 重试」变成
     * 「9s 后换到 1.3s 就能回的备选」，端到端从 ~60s 压到 ~10s。
     */
    public String chatQuick(List<AiMessage> messages, boolean jsonMode, String model, String userId) {
        return chatDetailed(messages, null, jsonMode, model, userId, 0, Budget.QUICK).content;
    }

    public String chatQuick(List<AiMessage> messages, boolean jsonMode, String model, String userId, int maxTokens) {
        return chatDetailed(messages, null, jsonMode, model, userId, maxTokens, Budget.QUICK).content;
    }

    /** 长文调用：预算放宽到 ai.chat.long-budget-ms，避免长文被默认读超时误杀 */
    public String chatLong(List<AiMessage> messages, boolean jsonMode, String model, String userId, int maxTokens) {
        return chatDetailed(messages, null, jsonMode, model, userId, maxTokens, Budget.LONG).content;
    }

    /**
     * 一次带降级信息的对话。
     *
     * <p>为什么要多一个返回值：主模型被限流时 AiClient 会自动换下游模型，但换完之后
     * 调用方一无所知——用户只看到「她突然变得干瘪、答非所问」，还以为人设坏了。
     * 降级必须能被上层拿到，才能告诉用户「这次答得不全」。
     *
     * @param degradeMessages 降级轮替换用的消息（短人设）。小模型撑不住几千字的完整人设，
     *                        拿同一份 prompt 硬问只会得到复读和模板句；传 null 表示降级轮沿用原消息
     */
    public AiReply chatDetailed(List<AiMessage> messages, List<AiMessage> degradeMessages, boolean jsonMode,
                                String model, String userId, int maxTokens) {
        return chatDetailed(messages, degradeMessages, jsonMode, model, userId, maxTokens, Budget.DEFAULT);
    }

    public AiReply chatDetailed(List<AiMessage> messages, List<AiMessage> degradeMessages, boolean jsonMode,
                                String model, String userId, int maxTokens, Budget budget) {
        long startedAt = System.currentTimeMillis();
        AiReply reply = null;
        Throwable error = null;
        // usage 由 executeChat 解析上游响应后回填；拿不到就是 null（未知 ≠ 零消耗）
        PromptEvalRecorder.Usage usage = new PromptEvalRecorder.Usage();
        try {
            reply = executeChat(messages, degradeMessages, jsonMode, model, userId, maxTokens, usage, budget);
            return reply;
        } catch (RuntimeException e) {
            error = e;
            throw e;
        } finally {
            String usedModel = reply != null && reply.model != null ? reply.model : model;
            String output = reply == null ? null : reply.content;
            if (aiTraceRecorder != null) {
                aiTraceRecorder.llm(messages, output, usedModel, startedAt, error,
                        usage.promptTokens(), usage.completionTokens());
            }
            if (promptEvalRecorder != null) {
                promptEvalRecorder.llm(messages, usedModel, jsonMode, false, maxTokens,
                        System.currentTimeMillis() - startedAt, usage, output, error, circuitState());
            }
        }
    }

    private AiReply executeChat(List<AiMessage> messages, List<AiMessage> degradeMessages, boolean jsonMode,
                                String model, String userId, int maxTokens,
                                PromptEvalRecorder.Usage usage, Budget budget) {
        ChatRound first = runChatRound(messages, jsonMode, model, userId, maxTokens, usage, false, false, budget);
        if (first.ok) {
            return AiReply.of(first.content, model);
        }
        if (!first.degradable) {
            return AiReply.failed();   // 鉴权/参数这类错，换谁都是同一个错
        }
        // 降级轮换短人设：小模型拿完整人设只会复读模板句（见 PromptBuilder.chatSystemCompact）
        List<AiMessage> degradeMsgs = degradeMessages != null ? degradeMessages : messages;
        // 按链依次试：免费模型挤爆是常态，一个备胎不够
        for (String candidate : fallbackChainFor(model, userId)) {
            log.warn("主模型不可用（{}），降级尝试: {} -> {}", first.reason, model, candidate);
            ChatRound next = runChatRound(degradeMsgs, jsonMode, candidate, userId, maxTokens, usage, true, true, budget);
            if (next.ok) {
                return AiReply.degraded(next.content, candidate, first.reason);
            }
        }
        return AiReply.failed();
    }

    /**
     * 按预算档位挑 RestTemplate：读超时在构造时固定，所以只能靠实例区分。
     * 分档参数 <= 0 时退回默认模板，保证关掉开关也能正常工作。
     */
    private RestTemplate templateFor(Budget budget) {
        if (budget == Budget.QUICK && quickBudgetMs > 0 && restTemplateQuick != null) {
            return restTemplateQuick;
        }
        if (budget == Budget.LONG && longBudgetMs > 0 && restTemplateLong != null) {
            return restTemplateLong;
        }
        return restTemplate;
    }

    /**
     * 一次对话的结果：正文 + 它到底是谁答的。
     * 调用方只需要 content；degraded 用来决定要不要给用户一句提示。
     */
    public static final class AiReply {
        public final String content;
        /** true = 主模型没答上，这条是下游模型答的 */
        public final boolean degraded;
        /** 实际出话的模型；失败时为 null */
        public final String model;
        /** 降级原因（429 / 熔断器打开 / 空正文 …），仅日志与排障用 */
        public final String reason;

        private AiReply(String content, boolean degraded, String model, String reason) {
            this.content = content;
            this.degraded = degraded;
            this.model = model;
            this.reason = reason;
        }

        static AiReply of(String content, String model) {
            return new AiReply(content, false, model, null);
        }

        static AiReply degraded(String content, String model, String reason) {
            return new AiReply(content, true, model, reason);
        }

        static AiReply failed() {
            return new AiReply(null, false, null, null);
        }
    }

    /**
     * 降级链：主模型之后按顺序尝试的模型，全部走 fast 端点。
     * <p>
     * 为什么是链而不是单个备胎：免费模型的高峰期是错开的——8B 挤爆时 27B 未必挤，
     * 27B 也挂了还有 7B 垫底。多试一次的成本只是几百毫秒，比让用户看到「AI 调用失败」划算。
     * <p>
     * BYOK 用户返回空：他自己的 Key 属于他自己的服务商，不能拿去请求我们配的端点。
     */
    private List<String> fallbackChainFor(String currentModel, String userId) {
        if (!fastFallbackEnabled) {
            return Collections.emptyList();
        }
        if (fastBaseUrl == null || fastBaseUrl.trim().isEmpty()) {
            return Collections.emptyList();
        }
        String resolved = resolveKey(userId);
        if (resolved == null || currentKeySource(resolved, userId) != KeySource.SYSTEM) {
            return Collections.emptyList();
        }
        List<String> chain = new ArrayList<>();
        String raw = fallbackModelsConfig == null ? "" : fallbackModelsConfig.trim();
        for (String part : raw.split(",")) {
            String m = part.trim();
            if (!m.isEmpty() && !m.equals(currentModel) && !chain.contains(m)) {
                chain.add(m);
            }
        }
        // 没配链就退回单个快模型，行为与之前一致
        if (chain.isEmpty() && fastModel != null && !fastModel.trim().isEmpty()
                && !fastModel.equals(currentModel)) {
            chain.add(fastModel);
        }
        return chain;
    }

    /**
     * 这个模型要不要显式关思考。
     * <p>
     * 只对推理模型（默认匹配 Qwen3）加 enable_thinking:false。降级链跨服务商时这一条很关键：
     * 对 GLM 发这个字段属于不认识的参数，可能直接 400；而 Qwen3 不关就会把 max_tokens
     * 全烧在思考上，回来正文是空的。
     */
    private boolean shouldDisableThinking(String effModel) {
        if (!disableThinking || effModel == null) {
            return false;
        }
        String raw = disableThinkingModels == null ? "Qwen3" : disableThinkingModels;
        for (String part : raw.split(",")) {
            String keyword = part.trim();
            if (!keyword.isEmpty() && effModel.toLowerCase().contains(keyword.toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 一次非流式请求。返回结构而不是裸 null，是因为调用方需要区分「429」和「真的坏了」：
     * 前者值得换一个服务商再试一次，后者换谁都没用。
     *
     * @param bypassCircuit 降级轮次跳过熔断闸门：熔断器和上游限流是两回事，
     *                      429 风暴会把全局熔断打开，此时若还按闸门走，等于把降级通道也一起关掉
     */
    private ChatRound runChatRound(List<AiMessage> messages, boolean jsonMode, String model, String userId,
                                   int maxTokens, PromptEvalRecorder.Usage usage, boolean bypassCircuit,
                                   boolean forceFastEndpoint, Budget budget) {
        // 快模型独立路由：命中 ai.fast-model 才自动切；降级链上的候选模型靠 forceFastEndpoint 强制切，
        // 否则它们会带着 fast 服务商的模型名去打主端点，必然 4xx
        boolean fastRoute = forceFastEndpoint || (fastBaseUrl != null && !fastBaseUrl.trim().isEmpty()
                && model != null && model.equals(fastModel));
        String resolvedKey;
        KeySource keySource;
        if (fastRoute) {
            // BYOK 用户 Key 属于用户自己的服务商，不能用于快模型服务商；只用 fast Key，空则回落系统主 Key
            resolvedKey = isKeyValid(fastApiKey) ? fastApiKey.trim()
                    : (isKeyValid(apiKey) ? apiKey.trim() : null);
            keySource = KeySource.SYSTEM;
            if (resolvedKey == null) {
                log.warn("快模型服务未配置：ai.fast-api-key 与 ai.api-key 均为空");
                return ChatRound.failed();
            }
        } else {
            resolvedKey = resolveKey(userId);
            if (resolvedKey == null) {
                log.warn("AI 服务未配置：用户 Key 与系统默认 Key 均为空");
                return ChatRound.failed();
            }
            keySource = currentKeySource(resolvedKey, userId);
        }
        throttle();
        if (!bypassCircuit && !tryAcquire()) {
            log.warn("AI 熔断器打开中，本次请求快速失败（可降级时上层会换快模型）");
            return ChatRound.degradable("熔断器打开");
        }
        String effModel = fastRoute ? model : chatModelOf(resolvedKey, userId, model);
        JSONObject body = new JSONObject();
        body.put("model", effModel);
        body.put("messages", JSON.parseArray(JSON.toJSONString(messages)));
        body.put("temperature", 0.8);
        if (maxTokens > 0) {
            // 只给非 JSON 模式用：JSON 模式截断会导致解析失败，那类调用一律传 0
            body.put("max_tokens", maxTokens);
        }
        if (jsonMode) {
            body.put("response_format", JSONObject.parseObject("{\"type\":\"json_object\"}"));
        }
        if (shouldDisableThinking(effModel)) {
            // 只对 Qwen3 这类推理模型加；GLM 走的是 thinking:{type:disabled}，不认这个字段
            body.put("enable_thinking", false);
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(resolvedKey);

        String url = (fastRoute ? fastBaseUrl.trim() : chatBaseOf(resolvedKey, userId)) + "/chat/completions";
        String bodyStr = body.toJSONString();
        if (log.isDebugEnabled()) {
            log.debug("AI 请求 url={}, model={}, messages={}, keySource={}, body={}",
                    url, effModel, messages.size(), keySource,
                    bodyStr.substring(0, Math.min(500, bodyStr.length())));
        }

        int attempts = maxRetries < 0 ? 0 : maxRetries;
        Exception lastErr = null;
        RestTemplate template = templateFor(budget);
        for (int attempt = 0; attempt <= attempts; attempt++) {
            try {
                ResponseEntity<String> response = template.postForEntity(
                        url,
                        new HttpEntity<>(bodyStr, headers),
                        String.class);

                String responseBody = response.getBody();
                if (log.isDebugEnabled()) {
                    log.debug("AI 响应 status={}, body={}",
                            response.getStatusCode(),
                            responseBody != null ? responseBody.substring(0, Math.min(1000, responseBody.length())) : "null");
                }

                JSONObject json = JSON.parseObject(responseBody);
                recordUsage(json, usage);
                if (json.containsKey("error")) {
                    log.warn("AI 返回错误: {}", json.getString("error"));
                    onFailure();
                    return ChatRound.failed();
                }
                JSONArray choices = json.getJSONArray("choices");
                if (choices == null || choices.isEmpty()) {
                    log.warn("AI 响应无 choices: {}", responseBody);
                    onFailure();
                    return ChatRound.failed();
                }
                String content = choices.getJSONObject(0).getJSONObject("message").getString("content");
                log.debug("AI 回复长度: {}", content != null ? content.length() : 0);
                // 推理模型（Qwen3 / 星辰 / DeepSeek-R 系列）会先写 reasoning_content，
                // 一旦 max_tokens 被思考过程吃光，content 就会是空串或 null。
                // 空回复对调用方等于失败，但以前这里照样算 ok，于是既不降级也不报错，
                // 用户看到的是「模型回了个空白」——比报错更难查。
                if (content == null || content.trim().isEmpty()) {
                    log.warn("AI 返回空正文（很可能是 reasoning 吃光了 max_tokens），转降级");
                    onFailure();
                    return ChatRound.degradable("空正文");
                }
                onSuccess();
                return ChatRound.ok(content);
            } catch (HttpClientErrorException e) {
                // 429 限流：可重试，指数退避
                if (e.getStatusCode().value() == 429 && attempt < rateLimitRetries) {
                    long wait = rateLimitBackoffMs * (1L << attempt);
                    log.warn("AI 限流 429，{}ms 后重试（第 {}/{} 次）", wait, attempt + 1, rateLimitRetries);
                    try {
                        Thread.sleep(wait);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    continue;
                }
                if (e.getStatusCode().value() == 429) {
                    // 退避用尽仍是 429：这叫"这家现在不给算"，不是"请求写错了"。
                    // 标成可降级，让上层换快模型服务商再试一次，而不是笼统失败。
                    onFailure();
                    return ChatRound.degradable("429");
                }
                // 其他 4xx：请求本身有问题（参数/鉴权/余额），重试无意义，直接失败。
                // 注意：失败原因只进日志，绝不当作模型正文返回，避免调用方把报错念给用户。
                log.warn("AI 客户端错误 status={}, body={}", e.getStatusCode(), e.getResponseBodyAsString());
                onFailure();
                return ChatRound.failed();
            } catch (HttpServerErrorException e) {
                // 5xx：对方自己炸了，可能是瞬时故障，值得原地再试一次
                lastErr = e;
                log.warn("AI 调用失败（5xx，第 {}/{} 次）: {}",
                        attempt + 1, attempts + 1, e.getMessage());
            } catch (ResourceAccessException e) {
                // 超时 / 连接被断：**不原地重试**。
                // 上游排队时（免费池 1305）请求会一直挂到读超时，重试同一个模型只是把 30s 变成 60s，
                // 一分钟里一个字节都没多拿到。换一家往往 1s 就能回，所以直接跳出进降级链。
                lastErr = e;
                log.warn("AI 调用超时/网络异常，不原地重试，直接降级: {}", e.getMessage());
                break;
            }
        }
        // 走到这里的只有 5xx 和网络异常/超时（4xx 在上面已经直接返回了）。
        // 这两类恰恰是「换一家大概率立刻就好」：上游模型下线时请求会一直挂到读超时，
        // 5xx 则是对方自己炸了。以前这里返回 failed（不可降级），结果降级通道等于摆设——
        // 一个下线的模型名就能让 AI 彻底不可用，而旁边明明还有一家能回。
        log.error("AI 调用重试 {} 次后仍失败，转降级：{}", attempts, lastErr);
        onFailure();
        return ChatRound.degradable(lastErr == null ? "5xx/网络异常" : lastErr.getClass().getSimpleName());
    }

    /**
     * 一次非流式请求的结局。
     * <p>
     * 不用裸 null 是为了把「换个服务商还有救」和「真的坏了」分开：
     * 429（这家现在不给算）、熔断器打开（我们自己的闸门，不代表对方坏了）都属于前者，
     * 换到快模型往往立刻就能回；鉴权/参数/余额这类换谁都是同一个错，不值得再打一次。
     */
    private static final class ChatRound {

        private final boolean ok;
        private final boolean degradable;
        private final String reason;
        private final String content;

        private ChatRound(boolean ok, boolean degradable, String reason, String content) {
            this.ok = ok;
            this.degradable = degradable;
            this.reason = reason;
            this.content = content;
        }

        private static ChatRound ok(String content) {
            return new ChatRound(true, false, null, content);
        }

        private static ChatRound degradable(String reason) {
            return new ChatRound(false, true, reason, null);
        }

        private static ChatRound failed() {
            return new ChatRound(false, false, null, null);
        }
    }

    public String chat(List<AiMessage> messages) {
        return chat(messages, false);
    }

    // ================= streamChat —— 公开签名不变 =================

    /**
     * 流式对话：上游 stream=true，逐 delta 回调 onDelta（边生成边推给客户端）。
     * 返回完整文本；上游失败返回 null；客户端中途断开则中断流并返回 null（已收到的部分由调用方通过回调处理）。
     * 流式不做重试（无法重试到中间帧），只保留全局限速和熔断。
     */
    public String streamChat(List<AiMessage> messages, java.util.function.Consumer<String> onDelta) {
        return streamChat(messages, onDelta, null);
    }

    public String streamChat(List<AiMessage> messages, java.util.function.Consumer<String> onDelta, String userId) {
        long startedAt = System.currentTimeMillis();
        String output = null;
        Throwable error = null;
        try {
            output = executeStreamChat(messages, onDelta, userId);
            return output;
        } catch (RuntimeException e) {
            error = e;
            throw e;
        } finally {
            if (aiTraceRecorder != null) {
                aiTraceRecorder.llm(messages, output, model, startedAt, error, null, null);
            }
            if (promptEvalRecorder != null) {
                // 流式响应默认不带 usage，这里传 null：记录里显示"未知"，不要伪装成 0 消耗
                promptEvalRecorder.llm(messages, model, false, true, 0,
                        System.currentTimeMillis() - startedAt, null, output, error, circuitState());
            }
        }
    }

    private String executeStreamChat(List<AiMessage> messages, java.util.function.Consumer<String> onDelta, String userId) {
        String resolvedKey = resolveKey(userId);
        if (resolvedKey == null) return null;
        throttle();
        StreamRound first;
        if (tryAcquire()) {
            first = runStreamRound(messages, onDelta, chatBaseOf(resolvedKey, userId),
                    chatModelOf(resolvedKey, userId, model), resolvedKey);
        } else {
            // 熔断器打开只说明「这家最近不行」，不代表快模型那家也不行；
            // 而且它本来就是被 429 打开的——恰恰是降级最该发生的时候
            log.warn("AI 熔断器打开中，流式请求改走快模型");
            first = StreamRound.retryable("熔断器打开");
        }
        if (first.ok) {
            return first.text;
        }
        if (!first.retryable) {
            return null;   // 已经吐过字再换家，用户会看到两段拼接
        }
        String fastKey = fastKeyOrNull();
        if (fastKey == null) {
            return null;
        }
        StreamRound round = first;
        for (String candidate : fallbackChainFor(model, userId)) {
            log.warn("流式降级尝试: {} -> {}（原因: {}）", model, candidate, round.reason);
            round = runStreamRound(messages, onDelta, fastBaseUrl.trim(), candidate, fastKey);
            if (round.ok) {
                return round.text;
            }
            if (!round.retryable) {
                // 这一家已经吐了几个字才断：再换一家就是两段拼接，宁可少说也别精神分裂
                break;
            }
        }
        return null;
    }

    /**
     * 一次流式请求的结局。
     * <p>
     * retryable 专指「换一家还有救」：429 限流、或者上游一直不吐第一个字。
     * 已经吐了一部分再断的，绝不能重试——那会让用户看到两段拼接的回复。
     */
    private static final class StreamRound {

        private final boolean ok;
        private final boolean retryable;
        private final String text;
        private final String reason;

        private StreamRound(boolean ok, boolean retryable, String text, String reason) {
            this.ok = ok;
            this.retryable = retryable;
            this.text = text;
            this.reason = reason;
        }

        private static StreamRound ok(String text) {
            return new StreamRound(true, false, text, null);
        }

        private static StreamRound retryable(String reason) {
            return new StreamRound(false, true, null, reason);
        }

        private static StreamRound failed() {
            return new StreamRound(false, false, null, null);
        }
    }

    private StreamRound runStreamRound(List<AiMessage> messages, java.util.function.Consumer<String> onDelta,
                                       String base, String effModel, String key) {
        JSONObject body = new JSONObject();
        body.put("model", effModel);
        body.put("messages", JSON.parseArray(JSON.toJSONString(messages)));
        body.put("temperature", 0.8);
        body.put("stream", true);
        if (shouldDisableThinking(effModel)) {
            body.put("enable_thinking", false);
        }

        StringBuilder full = new StringBuilder();
        AtomicBoolean firstSeen = new AtomicBoolean(false);
        AtomicBoolean timedOut = new AtomicBoolean(false);
        AtomicReference<java.util.stream.Stream<String>> opened = new AtomicReference<>();
        ScheduledFuture<?> watchdog = null;
        // 响应头预算：拿不到响应头就说明上游还在排队，这段也要计入首帧
        long headerBudget = firstFrameTimeoutMs > 0
                ? firstFrameTimeoutMs : Math.max(readTimeout * 2L, 60000L);
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(base + "/chat/completions"))
                    .timeout(Duration.ofMillis(Math.max(readTimeout * 2L, 60000L)))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + key)
                    .POST(HttpRequest.BodyPublishers.ofString(body.toJSONString()))
                    .build();
            // 用 sendAsync + 自己掐表，而不是把 request timeout 调小：
            // request timeout 管的是整条交换，调小会把「回复很长、慢慢流」的正常请求一起掐掉；
            // 这里要限的只是「响应头什么时候回来」，future 完成即代表拿到响应头。
            java.util.concurrent.CompletableFuture<HttpResponse<java.util.stream.Stream<String>>> pending =
                    httpClient().sendAsync(request, HttpResponse.BodyHandlers.ofLines());
            HttpResponse<java.util.stream.Stream<String>> response;
            try {
                response = pending.get(headerBudget, TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException te) {
                pending.cancel(true);
                log.warn("AI 流式首帧超时 {}ms（上游未响应），放弃本条流", firstFrameTimeoutMs);
                onFailure();
                return StreamRound.retryable("首帧超时");
            }
            if (response.statusCode() != 200) {
                log.warn("AI 流式响应异常 status={}", response.statusCode());
                onFailure();
                // 还停在响应头阶段、一个字都没吐，所以换一家重来不会有「拼接」问题。
                // 5xx 是对方自己炸了，跟 429 一样属于「换一家还有救」；4xx 才是请求本身有问题。
                boolean anotherVendorHelps = response.statusCode() == 429 || response.statusCode() >= 500;
                return anotherVendorHelps
                        ? StreamRound.retryable("HTTP " + response.statusCode())
                        : StreamRound.failed();
            }
            try (java.util.stream.Stream<String> lines = response.body()) {
                opened.set(lines);
                watchdog = startFirstFrameWatchdog(firstSeen, timedOut, opened);
                lines.forEach(line -> {
                    if (!line.startsWith("data:")) return;
                    String payload = line.substring(5).trim();
                    if (payload.isEmpty() || "[DONE]".equals(payload)) return;
                    try {
                        JSONObject chunk = JSON.parseObject(payload);
                        JSONArray choices = chunk.getJSONArray("choices");
                        if (choices == null || choices.isEmpty()) return;
                        JSONObject delta = choices.getJSONObject(0).getJSONObject("delta");
                        String piece = delta == null ? null : delta.getString("content");
                        if (piece == null || piece.isEmpty()) return;
                        firstSeen.set(true);
                        full.append(piece);
                        if (onDelta != null) {
                            try {
                                onDelta.accept(piece);
                            } catch (Exception down) {
                                // 下游写不进（客户端断开等）：中断整个流
                                throw new RuntimeException(down);
                            }
                        }
                    } catch (RuntimeException down) {
                        throw down;
                    } catch (Exception parse) {
                        log.debug("忽略无法解析的流片段: {}", payload);
                    }
                });
            } finally {
                if (watchdog != null) {
                    watchdog.cancel(false);
                }
            }
            onSuccess();
            return StreamRound.ok(full.toString());
        } catch (Exception e) {
            if (watchdog != null) {
                watchdog.cancel(false);
            }
            if (e instanceof java.net.http.HttpTimeoutException) {
                // 连响应头都没等到（网关要等模型吐字才回头）：和「有头没字」一样处理
                log.warn("AI 流式首帧超时 {}ms（上游未响应），放弃本条流", firstFrameTimeoutMs);
                onFailure();
                return StreamRound.retryable("首帧超时");
            }
            if (timedOut.get() && full.length() == 0) {
                // 看门狗开的枪：上游这么久一个字都没吐，继续等就是把用户晾在那里
                log.warn("AI 流式首帧超时 {}ms，放弃本条流", firstFrameTimeoutMs);
                onFailure();
                return StreamRound.retryable("首帧超时");
            }
            if (full.length() > 0) {
                // 已收到部分内容后中断：多半是客户端断开，不算 AI 故障，不计熔断。
                // 这种不能重试——重试会让用户看到两段拼接的回复。
                log.warn("AI 流式传输中断（已收到 {} 字）: {}", full.length(), e.getMessage());
                return StreamRound.failed();
            }
            log.warn("AI 流式调用失败: {}", e.getMessage());
            onFailure();
            return StreamRound.failed();
        }
    }

    /**
     * 首帧看门狗：到点还没见到第一个增量，就把这条流关掉。
     * <p>
     * 只能靠关流让阻塞中的读抛异常——HTTP 流是阻塞读，光设标志位没用，
     * 下一个字节迟迟不来时线程不会自己醒过来。
     */
    private ScheduledFuture<?> startFirstFrameWatchdog(AtomicBoolean firstSeen, AtomicBoolean timedOut,
                                                       AtomicReference<java.util.stream.Stream<String>> opened) {
        if (firstFrameTimeoutMs <= 0) {
            return null;
        }
        return watchdogScheduler().schedule(() -> {
            if (firstSeen.get()) {
                return;
            }
            timedOut.set(true);
            java.util.stream.Stream<String> lines = opened.get();
            try {
                if (lines != null) {
                    lines.close();
                }
            } catch (Exception closeFailed) {
                log.debug("首帧看门狗关流失败: {}", closeFailed.getMessage());
            }
        }, firstFrameTimeoutMs, TimeUnit.MILLISECONDS);
    }

    /** 看门狗用单线程守护调度器：只为定时关流，不承载任何业务 */
    private volatile ScheduledExecutorService watchdogScheduler;

    private ScheduledExecutorService watchdogScheduler() {
        if (watchdogScheduler == null) {
            synchronized (this) {
                if (watchdogScheduler == null) {
                    watchdogScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                        Thread t = new Thread(r, "ai-first-frame-watchdog");
                        t.setDaemon(true);
                        return t;
                    });
                }
            }
        }
        return watchdogScheduler;
    }

    /** 快模型 Key：优先独立配置，未配置回落系统主 Key；都不可用返回 null */
    private String fastKeyOrNull() {
        if (isKeyValid(fastApiKey)) {
            return fastApiKey.trim();
        }
        return isKeyValid(apiKey) ? apiKey.trim() : null;
    }

    /** java.net.http.HttpClient 懒加载：RestTemplate 不支持流式响应，这里专用 */
    private volatile java.net.http.HttpClient httpClient;

    private java.net.http.HttpClient httpClient() {
        if (httpClient == null) {
            synchronized (this) {
                if (httpClient == null) {
                    httpClient = HttpClient.newBuilder()
                            .connectTimeout(Duration.ofMillis(connectTimeout))
                            .build();
                }
            }
        }
        return httpClient;
    }

    /** 把上游返回的 token 用量回填到当前追踪链路 */
    private void recordUsage(JSONObject json, PromptEvalRecorder.Usage usage) {
        try {
            JSONObject u = json == null ? null : json.getJSONObject("usage");
            if (u == null) return;
            Integer promptTokens = u.getInteger("prompt_tokens");
            Integer completionTokens = u.getInteger("completion_tokens");
            if (usage != null) {
                usage.fill(promptTokens, completionTokens);
            }
            if (aiTraceRecorder != null) {
                aiTraceRecorder.noteUsage(promptTokens, completionTokens);
            }
        } catch (Exception e) {
            // 用量解析失败不影响对话
            log.debug("token 用量回填失败: {}", e.getMessage());
        }
    }

    // ================= embed —— 公开签名不变 =================

    /**
     * 文本向量化：调 SiliconFlow /embeddings，失败返回 null（调用方需降级处理）
     */
    public float[] embed(String text) {
        return embed(text, null);
    }

    public float[] embed(String text, String userId) {
        if (text == null || text.trim().isEmpty()) return null;
        long startedAt = System.currentTimeMillis();
        String cacheKey = embedCacheKey(text);
        float[] cached = embedCacheGet(cacheKey);
        if (cached != null) {
            EMBED_CACHE_HIT.incrementAndGet();
            log.debug("embedding 命中缓存 len={}", cached.length);
            if (aiTraceRecorder != null) {
                aiTraceRecorder.embed(text, cached.length, startedAt, null);
            }
            return cached;
        }
        EMBED_CACHE_MISS.incrementAndGet();
        float[] vec = null;
        Throwable error = null;
        try {
            vec = doEmbed(text, userId);
            return vec;
        } catch (RuntimeException e) {
            error = e;
            throw e;
        } finally {
            if (vec != null) {
                embedCachePut(cacheKey, vec);
            }
            if (aiTraceRecorder != null) {
                aiTraceRecorder.embed(text, vec == null ? null : vec.length, startedAt, error);
            }
        }
    }

    /**
     * 查询向量缓存：一轮对话里同一句话会被问两次。
     *
     * <p>{@code ChatServiceImpl.chat()} 先调 {@code getRelevant()}（内部 embed 一次），
     * 再调 {@code searchContext()}（又 embed 同一句）。实测单次 bge-m3 往返 0.44-0.46s，
     * 也就是每轮白烧 ~0.9s，两次算出来的向量一模一样。
     *
     * <p>只缓存**查询向量**，不缓存文档分片（后者由 VectorStore 自己管，且要跟内容变更走）。
     * 键带端点和模型名：BYOK 用户可能指向自己的 embedding 服务，同文本不同模型不能混用。
     */
    private final Map<String, EmbedCacheEntry> embedCache = Collections.synchronizedMap(
            new LinkedHashMap<String, EmbedCacheEntry>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, EmbedCacheEntry> eldest) {
                    return size() > embedCacheSize;
                }
            });

    private static final AtomicLong EMBED_CACHE_HIT = new AtomicLong();
    private static final AtomicLong EMBED_CACHE_MISS = new AtomicLong();

    /** 缓存条目：向量 + 绝对过期时刻 */
    private static final class EmbedCacheEntry {
        private final float[] vec;
        private final long expireAt;

        private EmbedCacheEntry(float[] vec, long expireAt) {
            this.vec = vec;
            this.expireAt = expireAt;
        }
    }

    /** embedding 端点（与 doEmbed 共用一处解析，避免两处漂移） */
    private String embedEndpoint() {
        return (embedBaseUrl != null && !embedBaseUrl.trim().isEmpty()
                ? embedBaseUrl.trim() : baseUrl) + "/embeddings";
    }

    /**
     * 缓存键：端点 + 模型 + 归一化文本。
     * 归一化必须和 doEmbed 的截断口径一致（1500 字符），否则同一段超长文本会算出两个键。
     */
    private String embedCacheKey(String text) {
        String t = text.replaceAll("\\s+", " ").trim();
        if (t.length() > 1500) {
            t = t.substring(0, 1500);
        }
        return embedEndpoint() + "#" + embeddingModel + "#" + t;
    }

    private float[] embedCacheGet(String key) {
        EmbedCacheEntry entry = embedCache.get(key);
        if (entry == null) {
            return null;
        }
        if (entry.expireAt < System.currentTimeMillis()) {
            embedCache.remove(key);
            return null;
        }
        return entry.vec;
    }

    private void embedCachePut(String key, float[] vec) {
        if (embedCacheSize <= 0 || vec == null) {
            return;
        }
        embedCache.put(key, new EmbedCacheEntry(vec, System.currentTimeMillis() + embedCacheTtlMs));
    }

    /** 缓存命中/未命中计数，供性能测试与排障读取（不清零，进程内累计） */
    public long embedCacheHits() {
        return EMBED_CACHE_HIT.get();
    }

    public long embedCacheMisses() {
        return EMBED_CACHE_MISS.get();
    }

    private float[] doEmbed(String text, String userId) {

        String embedUrl = embedEndpoint();

        // embedding Key：显式配置 ai.embed-api-key 时用独立凭据（embedding 与对话可能分属不同服务商）；
        // 未配置时保持原逻辑：用户 Key 优先，DeepSeek 用户没有 embeddings → 回落系统 Key
        String embedKey;
        if (isKeyValid(embedApiKey)) {
            embedKey = embedApiKey.trim();
        } else {
            String resolvedKey = resolveKey(userId);
            if (resolvedKey == null) return null;
            embedKey = resolvedKey;
            SysUser embedUser = userOf(userId);
            boolean customEndpoint = isUserKey(embedUser, resolvedKey)
                    && sanitizeBaseUrl(embedUser.getApiBaseUrl()) != null;
            // DeepSeek / 自定义端点不一定支持 bge-m3：embedding 回落系统 Key + 系统端点，保证 RAG 不断
            if (isDeepseekUser(resolvedKey, userId) || customEndpoint) {
                if (!isKeyValid(apiKey)) return null;
                embedKey = apiKey;
            }
        }
        JSONObject body = new JSONObject();
        body.put("model", embeddingModel);
        body.put("input", text.length() > 1500 ? text.substring(0, 1500) : text);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(embedKey);

        try {
            ResponseEntity<String> response = restTemplate.postForEntity(
                    embedUrl,
                    new HttpEntity<>(body.toJSONString(), headers),
                    String.class);
            JSONObject json = JSON.parseObject(response.getBody());
            JSONArray data = json.getJSONArray("data");
            if (data == null || data.isEmpty()) return null;
            JSONArray vec = data.getJSONObject(0).getJSONArray("embedding");
            float[] out = new float[vec.size()];
            for (int i = 0; i < vec.size(); i++) out[i] = vec.getFloatValue(i);
            return out;
        } catch (Exception e) {
            log.warn("Embedding 调用失败: {}", e.getMessage());
            return null;
        }
    }
}
