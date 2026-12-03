package com.mszlu.blog.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Milvus 向量存储的启用条件：开关打开 <b>且</b> 连接信息已配置，才装配 Milvus 实现。
 *
 * <p>为什么不能只看 {@code rag.vector.store=milvus}：生产 profile 把这个默认值设成 milvus，
 * 但 Zilliz Cloud 的 host / token 由环境变量注入。若没注入就装配，启动探活必然失败，
 * 而每次检索都要先撞一次连接超时才回落到 MySQL —— 用户看到的是「切了 Milvus 反而更慢」。
 * 这里把「开关」和「可用」分开：缺连接信息时直接退回零依赖的 MySQL 实现，并留一条 WARN
 * 说明怎么启用，避免静默地以错误配置上线。</p>
 *
 * <p>本地 dev 默认 {@code rag.vector.store=mysql}，本条件直接为 false，零外部依赖不变。</p>
 */
@Slf4j
public class MilvusEnabledCondition implements Condition {

    private static final String DEFAULT_HOST = "127.0.0.1";

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        String store = context.getEnvironment().getProperty("rag.vector.store", "mysql");
        if (store == null || !"milvus".equalsIgnoreCase(store.trim())) {
            return false;
        }
        String token = context.getEnvironment().getProperty("rag.milvus.token", "");
        String host = context.getEnvironment().getProperty("rag.milvus.host", DEFAULT_HOST);
        boolean configured = (token != null && !token.isBlank())
                || (host != null && !host.isBlank() && !isLoopback(host));
        if (!configured) {
            log.warn("rag.vector.store=milvus 但未配置 Milvus 连接（MILVUS_TOKEN 或 MILVUS_HOST），"
                    + "本次启动使用 MySQL 向量存储；配齐环境变量后重启即自动切换");
        }
        return configured;
    }

    private static boolean isLoopback(String host) {
        String h = host.trim();
        return DEFAULT_HOST.equals(h) || "localhost".equalsIgnoreCase(h) || "::1".equals(h);
    }
}
