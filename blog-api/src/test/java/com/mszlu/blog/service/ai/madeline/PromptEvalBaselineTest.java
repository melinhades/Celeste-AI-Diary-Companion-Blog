package com.mszlu.blog.service.ai.madeline;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.alibaba.fastjson.serializer.SerializerFeature;
import com.mszlu.blog.service.ai.AiClient;
import com.mszlu.blog.service.ai.AiMessage;
import com.mszlu.blog.service.ai.PromptBuilder;
import com.mszlu.blog.service.ai.PromptEvalRecorder;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 真实模型基线跑批：把评测集逐条喂给线上同一条决策提示词，产出一次可比对的 run。
 *
 * <p><b>为什么不做成"每次 verify 都跑"</b>：它要联网、花钱、结果不确定。CI 需要的是
 * 确定性，所以默认跳过（不设 {@code AI_EVAL=1} 时 {@link #runBaseline()} 直接 abort），
 * {@code mvn verify} 表现仍然是绿的、不联网。
 *
 * <p><b>它补的是哪块缺口</b>：{@code AgentEvalSetTest} 验的是规则分支（离线、确定），
 * 但它验不了"模型拿到这条提示词会不会照格式输出"。这一段只有真调一次模型才知道，
 * 而且只有跑<b>两遍</b>才知道哪些差异是模型自带的抖动、哪些是提示词改出来的。
 * 两次 run 的 jsonl 交给 {@code scripts/prompt-eval-diff.py} 做逐例差分。
 *
 * <p><b>判分为什么不用生产解析器</b>：这里的判分对象是"模型有没有遵守提示词里写的输出协议"
 * （只输出 JSON、action 只能是 tool/reply、mood 在白名单内），不是"生产解析器够不够宽容"。
 * 生产解析器带容错（剥 markdown 代码块、截取首尾花括号），拿它判分会把
 * "模型输出脏了"判成通过。两件事必须分开测：容错解析由 {@code MadelineAgentEngineTest} 覆盖，
 * 遵守协议由这里覆盖。
 *
 * <p>用法（在仓库根目录）：
 * <pre>
 *   AI_EVAL=1 AI_EVAL_RUN=before AI_EVAL_KEY=$DEEPSEEK_API_KEY \
 *     mvn -pl blog-api test -Dtest=PromptEvalBaselineTest
 * </pre>
 * 不设 {@code AI_EVAL_RUN} 时按时间戳命名，同一分钟内重跑会追加到同一个文件——
 * 追加是刻意的，差分脚本按 caseId+step 配对，同文件出现重复配对会被它报出来。
 */
class PromptEvalBaselineTest {

    /** 总开关：只有显式设成 1 才联网。用一个不像"密钥"的名字，避免被误认为生产配置 */
    private static final String ENV_ENABLE = "AI_EVAL";

    private static final String ENV_KEY = "AI_EVAL_KEY";
    private static final String ENV_BASE_URL = "AI_EVAL_BASE_URL";
    private static final String ENV_MODEL = "AI_EVAL_MODEL";
    private static final String ENV_RUN = "AI_EVAL_RUN";
    private static final String ENV_DIR = "AI_EVAL_DIR";

    /** 决策提示词允许的情绪标签。提示词里写死的七选一，判分必须跟着它 */
    private static final List<String> MOODS = List.of("默认", "可爱", "不安", "不开心", "惊讶", "怨恨", "无语");

    @Test
    void runBaseline() throws Exception {
        assumeTrue("1".equals(System.getenv(ENV_ENABLE)),
                "未设置 AI_EVAL=1，跳过真实模型基线（默认不联网、不花钱）");

        String key = firstNonBlank(System.getenv(ENV_KEY), System.getenv("DEEPSEEK_API_KEY"));
        assumeTrue(key != null, "没有可用 Key：设置 AI_EVAL_KEY 或 DEEPSEEK_API_KEY 后重跑");

        String baseUrl = firstNonBlank(System.getenv(ENV_BASE_URL),
                System.getenv("DEEPSEEK_API_KEY") != null ? "https://api.deepseek.com/v1" : "https://api.siliconflow.cn/v1");
        String model = firstNonBlank(System.getenv(ENV_MODEL), "deepseek-chat");
        String runId = firstNonBlank(System.getenv(ENV_RUN),
                "run-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")));
        Path outDir = Paths.get(firstNonBlank(System.getenv(ENV_DIR), "logs/prompt-eval")).toAbsolutePath();

        PromptEvalRecorder recorder = new PromptEvalRecorder();
        ReflectionTestUtils.setField(recorder, "dir", outDir.toString());
        // 存全量 prompt：基线 run 就是后面所有对照的参照物，事后想知道"当时到底发了什么"只能靠它
        ReflectionTestUtils.setField(recorder, "storePrompt", true);

        AiClient client = newStandaloneClient(baseUrl, key, model, recorder);

        System.out.println("[eval] runId=" + runId + " model=" + model + " base=" + baseUrl + " dir=" + outDir);

        List<AgentEvalSet.Case> cases = AgentEvalSet.load();
        List<JSONObject> verdicts = new ArrayList<>();
        int ok = 0;

        // 候选提示词：只追加到 system 末尾，用来在不改生产代码的前提下先量一遍效果。
        // 不用它做"永久改动"——提示词的正规入口是 PromptBuilder，这里只是 A/B 的临时探针。
        String suffix = System.getenv("AI_EVAL_PROMPT_SUFFIX");
        String systemPrompt = PromptBuilder.madelineAgent();
        if (suffix != null && !suffix.trim().isEmpty()) {
            systemPrompt = systemPrompt + "\n" + suffix.trim() + "\n";
            System.out.println("[eval] 使用候选提示词后缀: " + suffix.trim());
        }

        for (AgentEvalSet.Case c : cases) {
            List<AiMessage> messages = new ArrayList<>();
            messages.add(new AiMessage("system", systemPrompt));
            messages.add(new AiMessage("user", c.input));

            String output;
            try (PromptEvalRecorder.EvalContext ignored = PromptEvalRecorder.EvalContext.begin(runId, c.id)) {
                output = client.chat(messages, true, model, null);
            }

            Verdict v = judge(output);
            if (v.ok) {
                ok++;
            }
            JSONObject rec = new JSONObject(true);
            rec.put("caseId", c.id);
            rec.put("branch", c.branch);
            rec.put("ok", v.ok);
            rec.put("reason", v.reason);
            rec.put("action", v.action);
            rec.put("mood", v.mood);
            verdicts.add(rec);
            System.out.println("[eval] " + (v.ok ? "PASS" : "FAIL") + " " + c.id + " (" + v.reason + ")");
        }

        JSONObject summary = new JSONObject(true);
        summary.put("runId", runId);
        summary.put("model", model);
        summary.put("baseUrl", baseUrl);
        summary.put("total", cases.size());
        summary.put("ok", ok);
        summary.put("finishedAt", System.currentTimeMillis());
        summary.put("cases", verdicts);

        writeVerdicts(outDir, runId, summary);
        // 这一行刻意用 ASCII：Windows 控制台是 GBK，中文经 Maven 转手会变成乱码，
        // 而"跑了多少条过了几条"是唯一必须一眼看清的结论。
        System.out.println("[eval] protocol-ok " + ok + "/" + cases.size()
                + " -> " + outDir.resolve(runId + ".verdict.json"));

        // 一条都不通过说明不是"模型偶尔不听话"，而是 Key/端点/模型名配错了。
        // 这时让测试红，避免拿一份全是 EMPTY 的记录当基线。
        assertTrue(ok > 0, "全部用例都不合格，先确认 Key/端点/模型名是否正确，不要拿这份记录当基线");
    }

    /**
     * 逐条判分：只看模型有没有守住提示词里写死的输出契约，不看内容好坏。
     * 内容好不好只能人看，或者另起一次模型裁判——那属于 P1，不是基线该做的事。
     */
    private static Verdict judge(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return new Verdict(false, "EMPTY", null, null);
        }
        String s = raw.trim();
        // 提示词明确要求"不要 markdown 代码块"，所以这里不剥代码块：
        // 剥了就等于替模型把违规补上，基线会把不合规记成合规。
        if (s.startsWith("```")) {
            return new Verdict(false, "包了代码块", null, null);
        }
        int l = s.indexOf('{');
        int r = s.lastIndexOf('}');
        if (l != 0 || r != s.length() - 1) {
            // 前后有多余文字同样算违约；提示词要求"只输出 JSON，不要任何其他文字"
            return new Verdict(false, "JSON 前后有多余内容", null, null);
        }
        JSONObject obj;
        try {
            obj = JSON.parseObject(s);
        } catch (Exception e) {
            return new Verdict(false, "JSON 解析失败", null, null);
        }
        String action = obj.getString("action");
        if (!"tool".equals(action) && !"reply".equals(action)) {
            return new Verdict(false, "action 非法", action, obj.getString("mood"));
        }
        String mood = obj.getString("mood");
        if (mood == null || !MOODS.contains(mood)) {
            return new Verdict(false, "mood 不在白名单", action, mood);
        }
        if ("reply".equals(action)) {
            String plan = obj.getString("plan");
            if (plan == null || plan.trim().isEmpty()) {
                return new Verdict(false, "reply 缺 plan", action, mood);
            }
        } else {
            String tool = obj.getString("tool");
            if (tool == null || tool.trim().isEmpty()) {
                return new Verdict(false, "tool 缺工具名", action, mood);
            }
            JSONObject args = obj.getJSONObject("args");
            if (args == null || args.getString("text") == null) {
                // polishText 唯一的必填参数；缺了生产侧只能当失败处理
                return new Verdict(false, "tool 缺 args.text", action, mood);
            }
        }
        return new Verdict(true, "OK", action, mood);
    }

    /**
     * 不走 Spring 容器：{@code @SpringBootTest} 会把 MySQL/Redis/Milvus 全拉起来，
     * 一个跑提示词的批处理不该依赖这些。这里只把 AiClient 需要的字段灌进去。
     * userMapper / aiTraceRecorder 留空是合法的（它们是 {@code @Autowired(required=false)}）。
     */
    private static AiClient newStandaloneClient(String baseUrl, String key, String model,
                                               PromptEvalRecorder recorder) {
        AiClient client = new AiClient();
        ReflectionTestUtils.setField(client, "baseUrl", baseUrl);
        ReflectionTestUtils.setField(client, "apiKey", key);
        ReflectionTestUtils.setField(client, "model", model);
        ReflectionTestUtils.setField(client, "fastModel", model);
        ReflectionTestUtils.setField(client, "embeddingModel", "");
        ReflectionTestUtils.setField(client, "embedBaseUrl", "");
        ReflectionTestUtils.setField(client, "embedApiKey", "");
        ReflectionTestUtils.setField(client, "fastBaseUrl", "");
        ReflectionTestUtils.setField(client, "fastApiKey", "");
        ReflectionTestUtils.setField(client, "allowPrivateBaseUrl", false);
        ReflectionTestUtils.setField(client, "connectTimeout", 10_000);
        // 决策提示词有几千字，30s 的线上读超时在冷启动时不够，基线跑批放宽到 90s
        ReflectionTestUtils.setField(client, "readTimeout", 90_000);
        // 429 是唯一要重试的失败：免费/试用额度下 12 条用例连跑一定会撞限流，
        // 撞了就记成 EMPTY，等于把"我发太快"错记成"模型没答"。
        // AiClient 的实现细节：429 退避分支用 continue，而循环上界是 maxRetries，
        // maxRetries=0 时 continue 直接退出循环返回 null —— 所以必须放开 maxRetries 才生效。
        // 代价是 5xx/超时也会重试，但间隔已经拉到 4s，5xx 基本只剩真故障，重试反而是对的。
        ReflectionTestUtils.setField(client, "maxRetries", 3);
        ReflectionTestUtils.setField(client, "minIntervalMs", 4_000L);
        ReflectionTestUtils.setField(client, "rateLimitRetries", 3);
        ReflectionTestUtils.setField(client, "rateLimitBackoffMs", 6_000L);
        ReflectionTestUtils.setField(client, "circuitFailureThreshold", 100);
        ReflectionTestUtils.setField(client, "circuitOpenDurationMs", 0L);
        ReflectionTestUtils.setField(client, "promptEvalRecorder", recorder);
        client.init();
        return client;
    }

    private static void writeVerdicts(Path dir, String runId, JSONObject summary) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(runId + ".verdict.json"),
                JSON.toJSONString(summary, SerializerFeature.PrettyFormat, SerializerFeature.WriteMapNullValue),
                StandardCharsets.UTF_8);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return null;
    }

    /** 一条用例的判分结果。字段直接进 verdict.json，给差分脚本读 */
    private static final class Verdict {

        final boolean ok;
        final String reason;
        final String action;
        final String mood;

        Verdict(boolean ok, String reason, String action, String mood) {
            this.ok = ok;
            this.reason = reason;
            this.action = action;
            this.mood = mood;
        }
    }
}
