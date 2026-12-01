package com.mszlu.blog.service.ai;

import java.util.List;

/**
 * token 估算的唯一实现。
 *
 * <p><b>为什么要有这个类</b>：项目里原来有两份估算，而且算法不一样——
 * {@code AgentLoopGuard} 用 {@code chars / 1.5}（中文 3 字 ≈ 2 token），
 * {@code PromptEvalRecorder} 用「CJK 1 字 1 token + ASCII 4 字符 1 token」（中文 3 字 = 3 token）。
 * 同一段提示词，问"账本还剩多少"和问"这次花了多少"，会得到相差约 1.5 倍的两个数。
 * 这不是精确度问题：<b>预算判断和记账用的不是同一把尺，两个数就永远对不上账</b>。
 * 所以统一到这里，两边都委托过来。
 *
 * <p><b>为什么取偏大的那一套</b>：估算必然不准，关键是不准的方向要可控。
 * 估小了会放行真正超预算的请求（上游报 400 或悄悄截断，最坏的失败形态）；
 * 估大了只是多裁一点历史。预算的目的是拦住数量级失控，不是精确计费，
 * 所以统一选保守的一侧：<b>宁可高估</b>。
 *
 * <p>明确不做的事：不调 tokenizer。引入 BPE 需要一个模型词表，
 * 而这里的调用方（预算是几十 k 量级、记账只做量级参考）不需要那个精度，
 * 却要为此承担一次额外的依赖和冷启动。
 */
public final class TokenEstimator {

    /** ASCII 平均多少字符折 1 token。英文经验值 4，取整时向上取整保证不低估 */
    private static final int ASCII_CHARS_PER_TOKEN = 4;

    private TokenEstimator() {
    }

    /**
     * 估算一段文本的 token 数。null / 空串返回 0。
     *
     * <p>按字符编码分两档：ASCII 走 4 字符 1 token，其余（中日韩、全角标点、emoji）按 1 字 1 token。
     * emoji 在真实 tokenizer 里通常要 2-3 个 token，这里按 1 算是低估——
     * 但 emoji 在提示词里占比极低，为它单独加一档不值得。
     */
    public static int of(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int ascii = 0;
        int nonAscii = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < 0x80) {
                ascii++;
            } else {
                nonAscii++;
            }
        }
        return nonAscii + (ascii + ASCII_CHARS_PER_TOKEN - 1) / ASCII_CHARS_PER_TOKEN;
    }

    /**
     * 估算一组消息的 token 数。
     *
     * <p>只算 role 和 content，不含协议开销（每条消息在上游会被包成
     * {@code {"role": "...", "content": "..."}}，实测大约 3-4 token/条）。
     * 不补这个常量，是因为消息条数在裁剪时本来就会变，补一个固定数只会让
     * "裁剪前"和"裁剪后"的账都偏同一个量，对判断没帮助。
     */
    public static int ofAll(List<AiMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (AiMessage m : messages) {
            if (m == null) {
                continue;
            }
            total += of(m.getRole());
            total += of(m.getContent());
        }
        return total;
    }
}
