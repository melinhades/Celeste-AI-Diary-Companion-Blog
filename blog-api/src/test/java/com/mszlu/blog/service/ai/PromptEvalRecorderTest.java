package com.mszlu.blog.service.ai;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 评测记录器的回归。
 *
 * <p>这个类守的不是"记录功能能用"，而是三条容易被做错的语义：
 * <ul>
 *   <li><b>null 输出必须记成 EMPTY</b>，不能和 OK 混在一起——{@code AiClient} 有 7 个分支返回 null，
 *       混了之后就分不清"模型没答"和"根本没发出去"。</li>
 *   <li><b>拿不到的 token 记 null，不记 0</b>——「未知」和「零消耗」是两件事，
 *       混了会把漏统计伪装成省钱。</li>
 *   <li><b>promptHash 不能被拼接歧义碰撞</b>——撞了之后两次 run 的差分就是错的，
 *       而错得很安静。</li>
 * </ul>
 */
class PromptEvalRecorderTest {

    @TempDir
    Path tempDir;

    private PromptEvalRecorder recorderWithDir(Path dir, boolean storePrompt) {
        PromptEvalRecorder r = new PromptEvalRecorder();
        ReflectionTestUtils.setField(r, "dir", dir == null ? "" : dir.toString());
        ReflectionTestUtils.setField(r, "storePrompt", storePrompt);
        return r;
    }

    private List<AiMessage> sample() {
        return List.of(new AiMessage("system", "你是 Madeline"),
                new AiMessage("user", "帮我把这段润色一下"));
    }

    // ==================== 纯函数 ====================

    @Test
    void promptHash_isStableForSameContent() {
        assertEquals(PromptEvalRecorder.promptHash(sample()),
                PromptEvalRecorder.promptHash(sample()),
                "同样输入必须同 hash，否则差分时配不上对");
    }

    @Test
    void promptHash_changesWhenAnyFieldChanges() {
        String base = PromptEvalRecorder.promptHash(sample());
        String roleChanged = PromptEvalRecorder.promptHash(List.of(
                new AiMessage("user", "你是 Madeline"), new AiMessage("user", "帮我把这段润色一下")));
        String contentChanged = PromptEvalRecorder.promptHash(List.of(
                new AiMessage("system", "你是 Madeline"), new AiMessage("user", "帮我把这段润色一下。")));
        String reordered = PromptEvalRecorder.promptHash(List.of(
                new AiMessage("user", "帮我把这段润色一下"), new AiMessage("system", "你是 Madeline")));

        assertNotEquals(base, roleChanged, "role 变了 prompt 就变了");
        assertNotEquals(base, contentChanged, "一个标点也要能察觉");
        assertNotEquals(base, reordered, "消息顺序影响模型输出，hash 必须能体现");
    }

    @Test
    void promptHash_separatorPreventsConcatenationCollision() {
        // 不加入分隔符时，("user","ab") 和 ("userab","") 拼出来是同一个字符串
        String a = PromptEvalRecorder.promptHash(List.of(new AiMessage("user", "ab")));
        String b = PromptEvalRecorder.promptHash(List.of(new AiMessage("userab", "")));

        assertNotEquals(a, b, "角色名与内容必须可区分，否则两条不同 prompt 会撞成同一个 hash");
    }

    @Test
    void promptHash_handlesNullAndEmpty() {
        assertEquals("", PromptEvalRecorder.promptHash(null));
        assertEquals("", PromptEvalRecorder.promptHash(List.of()));
    }

    @Test
    void estimateTokens_cjkCostsMoreThanAscii() {
        int cjk = PromptEvalRecorder.estimateTokens("帮我把这段话润色一下");
        int ascii = PromptEvalRecorder.estimateTokens("abcdefghij");

        assertTrue(cjk > ascii, "同样字符数，中文 token 明显更多：" + cjk + " vs " + ascii);
        assertEquals(0, PromptEvalRecorder.estimateTokens(""));
        assertEquals(0, PromptEvalRecorder.estimateTokens(null));
    }

    // ==================== 状态语义 ====================

    @Test
    void status_nullOutputIsEmptyNotOk() {
        assertEquals("EMPTY", PromptEvalRecorder.statusOf(null, null),
                "上游 7 个分支返回 null，这些必须能和成功区分开");
        assertEquals("EMPTY", PromptEvalRecorder.statusOf("", null));
        assertEquals("OK", PromptEvalRecorder.statusOf("已润色", null));
        assertEquals("ERROR", PromptEvalRecorder.statusOf("半截输出", new RuntimeException("boom")),
                "抛异常时即使有部分输出也记 ERROR");
    }

    // ==================== 落盘 ====================

    @Test
    void record_writesOneJsonLineWithCoreFields() throws Exception {
        PromptEvalRecorder recorder = recorderWithDir(tempDir, false);
        PromptEvalRecorder.Usage usage = new PromptEvalRecorder.Usage();
        usage.fill(123, 45);

        recorder.llm(sample(), "deepseek-chat", true, false, 800, 210L, usage,
                "{\"action\":\"reply\"}", null, "CLOSED");

        Path file = tempDir.resolve("prod.jsonl");
        assertTrue(Files.exists(file), "指定目录后必须落盘");
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        assertEquals(1, lines.size());
        String line = lines.get(0);

        assertTrue(line.contains("\"promptTokens\":123"), "真实用量要落盘: " + line);
        assertTrue(line.contains("\"completionTokens\":45"));
        assertTrue(line.contains("\"latencyMs\":210"));
        assertTrue(line.contains("\"status\":\"OK\""));
        assertTrue(line.contains("\"circuit\":\"CLOSED\""));
        assertTrue(line.contains("\"promptHash\":\""), "hash 是差分的配对键，不能缺");
        assertTrue(line.contains("\"json\":true"));
        assertTrue(line.contains("\"msgCount\":2"));
    }

    @Test
    void record_unknownTokensStayNull() throws Exception {
        PromptEvalRecorder recorder = recorderWithDir(tempDir, false);

        // 流式路径拿不到 usage
        recorder.llm(sample(), "deepseek-chat", false, true, 0, 80L, null,
                "流式结果", null, "CLOSED");

        String line = Files.readAllLines(tempDir.resolve("prod.jsonl"), StandardCharsets.UTF_8).get(0);
        assertTrue(line.contains("\"promptTokens\":null"),
                "拿不到用量要记 null，记 0 会把漏统计伪装成零消耗: " + line);
    }

    @Test
    void record_offWhenDirBlank() {
        PromptEvalRecorder recorder = recorderWithDir(null, false);

        recorder.llm(sample(), "m", false, false, 0, 1L, null, "x", null, "CLOSED");

        assertFalse(Files.exists(tempDir.resolve("prod.jsonl")), "未配置目录时一行都不该写");
    }

    @Test
    void record_promptStoredOnlyWhenEnabled() throws Exception {
        recorderWithDir(tempDir, false)
                .llm(sample(), "m", false, false, 0, 1L, null, "out", null, "CLOSED");
        String off = Files.readAllLines(tempDir.resolve("prod.jsonl"), StandardCharsets.UTF_8).get(0);
        assertFalse(off.contains("\"prompt\":"), "默认不存全量 prompt，只要 hash 就能配对");

        PromptEvalRecorder on = recorderWithDir(tempDir, true);
        on.llm(List.of(new AiMessage("user", "第二个用例")), "m", false, false, 0, 1L, null, "out",
                null, "CLOSED");
        String withPrompt = Files.readAllLines(tempDir.resolve("prod.jsonl"), StandardCharsets.UTF_8).get(1);
        assertTrue(withPrompt.contains("[user] 第二个用例"), "开启后要能人工看差异: " + withPrompt);
    }

    @Test
    void record_truncatesHugeOutputAndFlagsIt() throws Exception {
        PromptEvalRecorder recorder = recorderWithDir(tempDir, true);
        String huge = "字".repeat(9000);

        recorder.llm(sample(), "m", false, false, 0, 1L, null, huge, null, "CLOSED");

        String line = Files.readAllLines(tempDir.resolve("prod.jsonl"), StandardCharsets.UTF_8).get(0);
        assertTrue(line.contains("\"outputTruncated\":true"), "截断必须留标记，否则以为模型只说了这么点");
        assertTrue(line.contains("\"outputChars\":9000"), "长度要记原值，不受截断影响");
    }

    @Test
    void record_carriesCaseIdAndIncrementsStep() throws Exception {
        PromptEvalRecorder recorder = recorderWithDir(tempDir, true);

        try (PromptEvalRecorder.EvalContext ctx =
                     PromptEvalRecorder.EvalContext.begin("run-2026-11-30", "crisis-01")) {
            recorder.llm(sample(), "m", true, false, 0, 5L, null, "决策", null, "CLOSED");
            recorder.llm(sample(), "m", false, true, 0, 9L, null, "正文", null, "CLOSED");
        }

        Path file = tempDir.resolve("run-2026-11-30.jsonl");
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        assertEquals(2, lines.size(), "同一用例的多次调用要落在同一个 run 文件里");
        assertTrue(lines.get(0).contains("\"caseId\":\"crisis-01\""));
        assertTrue(lines.get(0).contains("\"step\":1"));
        assertTrue(lines.get(1).contains("\"step\":2"), "一个 agent 用例有决策+正文两次调用，必须能分先后");
    }

    @Test
    void record_sanitizesRunIdSoItCannotEscapeDir() throws Exception {
        PromptEvalRecorder recorder = recorderWithDir(tempDir, true);

        try (PromptEvalRecorder.EvalContext ignored =
                     PromptEvalRecorder.EvalContext.begin("../../etc/passwd", "c1")) {
            recorder.llm(sample(), "m", false, false, 0, 1L, null, "x", null, "CLOSED");
        }

        try (var files = Files.list(tempDir)) {
            List<String> names = files.map(p -> p.getFileName().toString()).toList();
            assertEquals(1, names.size());
            assertEquals("______etc_passwd.jsonl", names.get(0), "runId 拼进文件名前必须过滤");
        }
    }

    // ==================== 失败隔离 ====================

    @Test
    void record_neverThrowsWhenDirIsUnusable() throws Exception {
        // 把"目录"指向一个普通文件：createDirectories 必然失败
        Path notADir = tempDir.resolve("iam-a-file.txt");
        Files.writeString(notADir, "x");
        PromptEvalRecorder recorder = recorderWithDir(notADir, true);

        assertDoesNotThrow(() -> recorder.llm(sample(), "m", false, false, 0, 1L, null, "x", null, "CLOSED"),
                "评测记录是旁路，写不进去也绝不能影响对话");
    }

    @Test
    void record_neverThrowsWhenMessagesWeird() {
        PromptEvalRecorder recorder = recorderWithDir(tempDir, true);

        assertDoesNotThrow(() -> recorder.llm(null, null, false, false, 0, 0L, null, null, null, null));
        assertDoesNotThrow(() -> recorder.llm(
                java.util.Arrays.asList(new AiMessage(null, null), null),
                "m", false, false, 0, 0L, null, null, null, null));
    }

    @Test
    void record_errorLineKeepsReason() throws Exception {
        PromptEvalRecorder recorder = recorderWithDir(tempDir, false);

        recorder.llm(sample(), "m", false, false, 0, 30L, null, null,
                new IllegalStateException("connect timed out"), "OPEN");

        String line = Files.readAllLines(tempDir.resolve("prod.jsonl"), StandardCharsets.UTF_8).get(0);
        assertTrue(line.contains("\"status\":\"ERROR\""));
        assertTrue(line.contains("connect timed out"), "失败原因要能事后归因，不能只有一行 WARN");
        assertTrue(line.contains("\"circuit\":\"OPEN\""), "输出为空时要能和熔断状态对上");
    }
}
