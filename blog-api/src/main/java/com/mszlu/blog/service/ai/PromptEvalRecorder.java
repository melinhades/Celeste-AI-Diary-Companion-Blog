package com.mszlu.blog.service.ai;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.alibaba.fastjson.serializer.SerializerFeature;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.List;

/**
 * Prompt 评测记录器：每次 LLM 调用落一行 JSONL，用于「改提示词前后」的可比对照。
 * <p>
 * 和 {@link AiTraceRecorder} 的分工：trace 是给后台看的业务链路回放（进库、给管理端读），
 * 这里是给评测用的机器可读证据（进文件、给 diff 脚本读）。两者都不参与业务判断。
 * <p>
 * 为什么需要它（而不是复用 trace）：
 * <ul>
 *   <li><b>prompt_hash</b>：trace 存的是文本，没法判断“这次调用和上次是不是同一个输入”。
 *       有了 hash，两次 run 才能按 case 对齐做逐例差分。</li>
 *   <li><b>caseId / step</b>：一个 agent 用例会打两三次 LLM（决策 + 正文 + 复核），
 *       没有这两个字段就分不清“哪几次调用属于同一个用例”。</li>
 *   <li><b>null 输出 + 熔断状态</b>：{@code AiClient} 有 7 个分支返回 null（无 Key、熔断、上游报错、
 *       choices 为空、4xx、重试耗尽）。这些在业务侧只留一行 WARN，事后完全无法区分
 *       “模型没答” 和 “根本没发出去”。这里把输出为空单独记成 EMPTY，并带上当时的熔断状态。</li>
 * </ul>
 * <p>
 * 默认关闭：{@code ai.eval.dir} 为空时不写任何文件。评测时指定目录即可，生产不需要动配置。
 * <p>
 * 所有写入失败都被吞掉——评测记录永远不能影响一次真实对话。
 */
@Component
@Slf4j
public class PromptEvalRecorder {

    /** 单文件上限：评测时误开在生产上也不至于把磁盘写满 */
    private static final long MAX_FILE_BYTES = 64L * 1024 * 1024;

    /** 落盘的 prompt / output 文本上限，避免单行几十 KB */
    private static final int MAX_STORED_TEXT = 8000;

    private static final String NO_CONTEXT_RUN = "prod";

    /** 评测输出目录。空 = 关闭 */
    @Value("${ai.eval.dir:}")
    private String dir;

    /** 是否落盘完整 prompt。默认不存：只要 hash 就能配对，存全量只为人工看差异 */
    @Value("${ai.eval.store-prompt:false}")
    private boolean storePrompt;

    private final Object writeLock = new Object();

    /** 文件写满只告警一次，避免每分钟刷日志 */
    private volatile boolean sizeWarned = false;

    // ==================== 调用上下文 ====================

    /**
     * 一次评测用例的上下文：同一 case 内的多次 LLM 调用共享 caseId，step 自增。
     * 用 ThreadLocal 而不是传参，是因为 {@code AiClient} 处在调用链最深处，
     * 不该为了记录而改所有上层签名（本项目的 {@code UserThreadLocal} 是同一套做法）。
     */
    public static final class EvalContext implements AutoCloseable {

        private static final ThreadLocal<EvalContext> CURRENT = new ThreadLocal<>();

        private final String runId;
        private final String caseId;
        private int step;

        private EvalContext(String runId, String caseId) {
            this.runId = runId;
            this.caseId = caseId;
        }

        /** 开一条上下文；嵌套调用会覆盖外层，close 后恢复为无上下文 */
        public static EvalContext begin(String runId, String caseId) {
            EvalContext ctx = new EvalContext(runId, caseId);
            CURRENT.set(ctx);
            return ctx;
        }

        static EvalContext current() {
            return CURRENT.get();
        }

        /** why：用例内部多次调用要能排出先后，否则差不出“第几步变差了” */
        int nextStep() {
            return ++step;
        }

        @Override
        public void close() {
            CURRENT.remove();
        }
    }

    /**
     * 上游返回的真实 token 用量。拿不到时为 null（流式响应默认不带 usage），
     * 此时记录里就是 null 而不是 0——「未知」和「零消耗」必须能区分开。
     */
    public static final class Usage {

        private Integer promptTokens;
        private Integer completionTokens;

        public Integer promptTokens() {
            return promptTokens;
        }

        public Integer completionTokens() {
            return completionTokens;
        }

        void fill(Integer prompt, Integer completion) {
            this.promptTokens = prompt;
            this.completionTokens = completion;
        }
    }

    // ==================== 记录入口 ====================

    /**
     * 记录一次 LLM 调用。不抛任何异常。
     *
     * @param usage 真实用量，可为 null（拿不到）
     * @param output 模型输出，null 表示这次没拿到回复（已单独标记为 EMPTY）
     * @param error 抛出的异常，成功时为 null
     */
    public void llm(List<AiMessage> messages, String model, boolean jsonMode, boolean stream,
                    int maxTokens, long latencyMs, Usage usage, String output, Throwable error,
                    String circuitState) {
        try {
            String d = dir;
            if (d == null || d.trim().isEmpty()) {
                return;
            }
            JSONObject rec = buildRecord(messages, model, jsonMode, stream, maxTokens,
                    latencyMs, usage, output, error, circuitState);
            // 必须带 WriteMapNullValue：默认会跳过 null 字段，而「usage 拿不到」记成缺字段
            // 就和「这笔记录压根没有这个字段」分不开了。null 是"未知"，必须显式写出来。
            append(resolveRunId(), JSON.toJSONString(rec, SerializerFeature.WriteMapNullValue));
        } catch (Exception e) {
            // 评测记录是旁路，任何失败都不能冒泡到对话链路
            log.debug("评测记录失败: {}", e.getMessage());
        }
    }

    JSONObject buildRecord(List<AiMessage> messages, String model, boolean jsonMode, boolean stream,
                           int maxTokens, long latencyMs, Usage usage, String output, Throwable error,
                           String circuitState) {
        EvalContext ctx = EvalContext.current();
        // ordered=true：字段顺序固定，两次 run 的同一行可以直接文本比对
        JSONObject rec = new JSONObject(true);
        rec.put("ts", System.currentTimeMillis());
        rec.put("caseId", ctx == null ? "" : ctx.caseId);
        rec.put("step", ctx == null ? 0 : ctx.nextStep());
        rec.put("model", model);
        rec.put("json", jsonMode);
        rec.put("stream", stream);
        rec.put("msgCount", messages == null ? 0 : messages.size());
        rec.put("promptHash", promptHash(messages));
        rec.put("promptChars", promptChars(messages));
        rec.put("promptTokens", usage == null ? null : usage.promptTokens());
        rec.put("completionTokens", usage == null ? null : usage.completionTokens());
        rec.put("maxTokens", maxTokens);
        rec.put("latencyMs", latencyMs);
        rec.put("status", statusOf(output, error));
        rec.put("circuit", circuitState);
        rec.put("outputChars", output == null ? 0 : output.length());
        putText(rec, "output", output);
        if (storePrompt) {
            putText(rec, "prompt", renderPrompt(messages));
        }
        if (error != null) {
            rec.put("error", truncate(String.valueOf(error.getMessage()), 1000));
        }
        return rec;
    }

    /**
     * 三种状态而不是两种：
     * 成功返回内容 = OK；成功但没内容 = EMPTY（无 Key / 熔断 / 上游报错 / choices 空都会被上游吞成 null）；
     * 抛异常 = ERROR。把 EMPTY 单列出来，是因为它在这套代码里是最常见的静默失败形态。
     */
    static String statusOf(String output, Throwable error) {
        if (error != null) {
            return "ERROR";
        }
        return output == null || output.isEmpty() ? "EMPTY" : "OK";
    }

    // ==================== 纯函数部分（可单测） ====================

    /**
     * prompt 指纹：role 与 content 用不可见分隔符连接后取 SHA-256。
     * <p>
     * 分隔符不能省。只用拼接会出现 {@code ("user","ab")} 与 {@code ("userab","")} 同 hash，
     * 前者是两个参数、后者是一个参数——碰撞之后差分就失真了。
     */
    public static String promptHash(List<AiMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (AiMessage m : messages) {
            if (m == null) {
                continue;
            }
            sb.append(m.getRole()).append('\u0001').append(m.getContent()).append('\u0002');
        }
        return sha256Hex(sb.toString());
    }

    static int promptChars(List<AiMessage> messages) {
        if (messages == null) {
            return 0;
        }
        int n = 0;
        for (AiMessage m : messages) {
            if (m == null) {
                continue;
            }
            n += m.getRole() == null ? 0 : m.getRole().length();
            n += m.getContent() == null ? 0 : m.getContent().length();
        }
        return n;
    }

    /**
     * token 粗估，委托给 {@link TokenEstimator}。保留这个方法是为了不改既有调用方和测试。
     *
     * <p>算法本身没变（它原本就是分语种的那一套），改的是<b>不再有第二份实现</b>：
     * 预算判断（{@link AgentLoopGuard} / {@link PromptBudget}）和记账（这里）从此用同一把尺，
     * 否则"这一轮花了多少"和"预算还剩多少"永远是两个数。
     */
    public static int estimateTokens(String text) {
        return TokenEstimator.of(text);
    }

    /** 把消息列表还原成可读文本，仅 store-prompt=true 时落盘 */
    static String renderPrompt(List<AiMessage> messages) {
        if (messages == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (AiMessage m : messages) {
            if (m == null) {
                continue;
            }
            sb.append("[").append(m.getRole()).append("] ").append(m.getContent()).append('\n');
        }
        return sb.toString();
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            // 拿不到 SHA-256 的环境不该让评测中断，退化成空 hash（差分时会显示为未配对）
            return "";
        }
    }

    private static void putText(JSONObject rec, String key, String text) {
        if (text == null) {
            rec.put(key, null);
            return;
        }
        if (text.length() > MAX_STORED_TEXT) {
            rec.put(key, text.substring(0, MAX_STORED_TEXT));
            rec.put(key + "Truncated", true);
        } else {
            rec.put(key, text);
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }

    // ==================== 落盘 ====================

    private String resolveRunId() {
        EvalContext ctx = EvalContext.current();
        String runId = ctx == null ? NO_CONTEXT_RUN : ctx.runId;
        return sanitize(runId);
    }

    /** runId 直接拼进文件名，做一次白名单过滤，避免 ../ 之类跑出目录 */
    private static String sanitize(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return NO_CONTEXT_RUN;
        }
        String s = raw.trim().replaceAll("[^A-Za-z0-9_-]", "_");
        return s.isEmpty() ? NO_CONTEXT_RUN : s;
    }

    private void append(String runId, String line) {
        String d = dir;
        Path root = Paths.get(d.trim());
        try {
            Files.createDirectories(root);
            Path file = root.resolve(runId + ".jsonl");
            synchronized (writeLock) {
                if (Files.exists(file) && Files.size(file) >= MAX_FILE_BYTES) {
                    if (!sizeWarned) {
                        sizeWarned = true;
                        log.warn("评测记录文件已达上限 {} 字节，停止写入: {}", MAX_FILE_BYTES, file);
                    }
                    return;
                }
                Files.writeString(file, line + System.lineSeparator(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (Exception e) {
            log.debug("评测记录落盘失败 dir={}: {}", d, e.getMessage());
        }
    }
}
