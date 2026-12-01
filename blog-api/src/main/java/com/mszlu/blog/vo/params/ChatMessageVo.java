package com.mszlu.blog.vo.params;

import lombok.Data;

@Data
public class ChatMessageVo {

    /** 消息 ID，聊天历史游标分页（beforeId）时用 */
    private String id;

    private String role;

    private String content;

    /** AI 角色的名字，role=assistant 时前端用来显示头像旁的名字 */
    private String personaName;

    /** AI 自己选定的语气标签：默认/不安/惊讶/怨恨/不开心/可爱/无语 */
    private String emotion;

    /** AI 是否主动发起了金羽毛呼吸邀请（true 时前端在说完 reply 后淡入羽毛游戏） */
    private Boolean feather;

    /**
     * 本轮提示：非空时前端在气泡下补一行小字（例如「这次换了个办法答」）。
     * 只用于本次响应，不进聊天历史。
     */
    private String notice;

    private Long createDate;
}
