-- 用户自定义 AI 端点（OpenAI 兼容）
-- 执行条件：ms_sys_user 已有 api_key / api_provider；SchemaInitializer 启动时也会幂等补齐这两列
ALTER TABLE ms_sys_user
    ADD COLUMN api_base_url VARCHAR(255) DEFAULT NULL
    COMMENT '自定义 OpenAI 兼容端点（含 /v1），为空则用系统默认或 DeepSeek 官方地址'
    AFTER api_provider;

-- 用户在该端点选定的对话模型；为空则沿用系统主模型 ai.model
ALTER TABLE ms_sys_user
    ADD COLUMN api_model VARCHAR(128) DEFAULT NULL
    COMMENT '自定义端点下选定的对话模型 id'
    AFTER api_base_url;
