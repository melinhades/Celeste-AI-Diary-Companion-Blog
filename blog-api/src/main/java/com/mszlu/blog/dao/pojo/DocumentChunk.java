package com.mszlu.blog.dao.pojo;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import lombok.Data;

@Data
public class DocumentChunk {

    @TableId(type = IdType.ASSIGN_ID)
    private String id;

    private String userId;

    /** diary */
    private String source;

    /** 日记ID（编辑重存时按它覆盖旧分片） */
    private String refId;

    private String title;

    private String content;

    /**
     * 章节路径，只在有层级结构的长文（lore 的 markdown）上有值，如「角色设定/过去」。
     * 日记是平铺流水，没有标题层级，这里为 null —— 不要为了填满字段编一个假层级。
     */
    private String headingPath;

    /**
     * 分片内容的指纹，用于「内容没变就别重新算向量」。
     * <p>
     * 注意算的是<b>送去嵌入的那段文本</b>（含标题前缀），不是 content 本身：
     * 只改标题时 content 不变，但向量必须重算，否则向量与文本语义脱节。
     */
    private String contentHash;

    /** 分片 token 估算（TokenEstimator），用于检索时按 token 预算拼上下文而非按条数 */
    private Integer tokenCount;

    /** 该分片在原文档内的段序（0 起），检索时据此告诉模型「这是第几段」并合并相邻段 */
    private Integer seqInDoc;

    private String embedding;

    private Long createDate;
}
