package com.mszlu.blog.service.ai;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 一个分片在「切分时就能确定」的元数据：指纹、token 量、段序、章节归属。
 *
 * <p>存在的理由是两个具体问题：
 *
 * <ol>
 *   <li><b>重存日记会重算所有向量。</b> 用户改一个错别字，整篇 8 片全部重新调嵌入接口。
 *       带上 {@link #contentHash} 之后，内容没变的分片可以直接复用旧向量。</li>
 *   <li><b>检索按条数拼上下文。</b> 5 条分片可能 300 token 也可能 3000 token，
 *       按条数限流等于没有上限。带上 {@link #tokenCount} 才能按预算截。</li>
 * </ol>
 *
 * <p>指纹算的是 {@code embedText}（真正送去嵌入的那段），不是 {@code content} 原文。
 * 这是刻意的：只改日记标题时 content 一个字都没变，但送进模型的向量输入变了
 * （前缀是「标题：正文」），此时复用旧向量会让向量与文本语义脱节——
 * 检索时会命中「标题关键词」，而向量里根本没有那个标题。
 */
public final class ChunkMeta {

    /** 分片正文（落库 content，进 prompt 的那段） */
    private final String content;

    /** 送去嵌入的完整文本（含标题 / 章节前缀）；指纹基于它 */
    private final String embedText;

    /** 章节路径，无层级结构时为 null */
    private final String headingPath;

    /** 原文内段序，0 起 */
    private final int seqInDoc;

    private final String contentHash;

    private final int tokenCount;

    private ChunkMeta(String content, String embedText, String headingPath, int seqInDoc) {
        this.content = content;
        this.embedText = embedText;
        this.headingPath = headingPath;
        this.seqInDoc = seqInDoc;
        this.contentHash = md5(embedText);
        this.tokenCount = TokenEstimator.of(content);
    }

    /**
     * @param content  分片正文
     * @param embedText 实际送去嵌入的文本（通常是「标题：正文」）
     * @param headingPath 章节路径，没有就传 null
     * @param seqInDoc 段序，0 起
     */
    public static ChunkMeta of(String content, String embedText, String headingPath, int seqInDoc) {
        if (content == null) {
            throw new IllegalArgumentException("content 不能为空");
        }
        // embedText 为空时退回 content：宁可指纹算正文，也不要算一个空串让所有分片撞成同一个 hash
        String effective = (embedText == null || embedText.isEmpty()) ? content : embedText;
        return new ChunkMeta(content, effective, headingPath, seqInDoc);
    }

    /** 无标题前缀、无章节的最简形态 */
    public static ChunkMeta plain(String content, int seqInDoc) {
        return of(content, content, null, seqInDoc);
    }

    public String content() {
        return content;
    }

    public String embedText() {
        return embedText;
    }

    public String headingPath() {
        return headingPath;
    }

    public int seqInDoc() {
        return seqInDoc;
    }

    public String contentHash() {
        return contentHash;
    }

    public int tokenCount() {
        return tokenCount;
    }

    /**
     * 内容指纹：MD5(embedText)，32 位小写十六进制。
     *
     * <p>用 MD5 不是因为它安全（这里完全没有安全语义），而是因为它短、
     * 可直接建唯一索引、且碰撞概率对「同一文档内的分片去重」这个用途远远够。
     */
    static String md5(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            // JDK 必须实现 MD5，这里走到说明运行环境坏了，不能假装成功
            throw new IllegalStateException("JVM 不支持 MD5", e);
        }
    }

    @Override
    public String toString() {
        return "ChunkMeta{seq=" + seqInDoc + ", hash=" + contentHash
                + ", tokens=" + tokenCount + ", heading=" + headingPath + "}";
    }
}
