package com.mszlu.blog.vo;

import lombok.Data;

@Data
public class ContextChunk {

    /** memory / diary / lore */
    private String source;

    private String text;

    /** 位置文案，如"3月12日记下的事"、"《雪》第2段"；拿不到可靠位置时为空 */
    private String label;

    private double score;

    /** token 估算；&lt;=0 表示未知，消费方现算 */
    private int tokenCount;

    public ContextChunk(String source, String text, String label, double score) {
        this(source, text, label, score, -1);
    }

    public ContextChunk(String source, String text, String label, double score, int tokenCount) {
        this.source = source;
        this.text = text;
        this.label = label;
        this.score = score;
        this.tokenCount = tokenCount;
    }

    public String sourceLabel() {
        if ("diary".equals(source)) return "她的日记";
        if ("lore".equals(source)) return "Celeste设定";
        return "你记得的事";
    }
}
