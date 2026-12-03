package com.mszlu.blog.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * OpenAPI 文档的元信息。
 *
 * <p>端点清单由 springdoc 从 Controller 注解自动生成，这里只补标题/版本/说明，
 * 不手写路径——手写契约会随代码漂移，正是这个项目要避免的问题。</p>
 *
 * <p>prod 里 {@code springdoc.*.enabled=false} 时文档端点不注册，本 Bean 只是个
 * 未被使用的普通对象，不会因此报错或暴露端点。</p>
 */
@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI blogOpenApi() {
        return new OpenAPI().info(new Info()
                .title("Celeste AI 日记伴侣 · API")
                .version("1.1")
                .description("日记、AI 陪写、圆桌、铭记与博客的 REST / SSE 接口。"
                        + " 带 Authorization: Bearer <token> 访问受保护端点；"
                        + " SSE 端点用 query token（EventSource 带不了 Header）。"));
    }
}
