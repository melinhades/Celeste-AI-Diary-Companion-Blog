package com.mszlu.blog.dao.pojo;

import lombok.Data;

@Data
public class SysUser {

    private String id;

    private String account;

    private Integer admin;

    private String avatar;

    private Long createDate;

    private Integer deleted;

    private String email;

    private Long lastLogin;

    private String mobilePhoneNumber;

    private String nickname;

    private String password;

    private String salt;

    private String status;

    /** 草莓余额（写日记/收集草莓籽获得，商店消费） */
    private Integer berry;

    /** 个性签名（me 页票根编辑） */
    private String signature;

    /** 用户自定义 AI API Key，为空则使用系统默认 Key（AiClient 内部路由） */
    private String apiKey;

    /** 自定义 Key 所属服务商：siliconflow（默认/空）| deepseek | custom；保存时由探测结果写入 */
    private String apiProvider;

    /** 用户自定义 OpenAI 兼容端点（含 /v1），为空则使用系统默认或 DeepSeek 官方地址 */
    private String apiBaseUrl;

    /** 用户在该端点选定的对话模型；为空则沿用系统主模型 */
    private String apiModel;
}