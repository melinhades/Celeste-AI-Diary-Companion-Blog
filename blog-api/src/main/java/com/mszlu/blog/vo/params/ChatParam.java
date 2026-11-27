package com.mszlu.blog.vo.params;

import lombok.Data;

@Data
public class ChatParam {

    private String content;

    /** 客户端生成的单次发送 ID：用于弱网重试/双击幂等，缺省则不启用 */
    private String clientMsgId;
}
