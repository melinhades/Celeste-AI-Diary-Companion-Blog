package com.mszlu.blog.config;

import io.swagger.v3.oas.models.OpenAPI;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OpenAPI 契约的静态门禁：不启动 Spring 上下文，只钉住三件容易悄悄坏掉的事。
 */
class OpenApiContractTest {

    private static final Path UI_PROPS = Path.of("src", "main", "resources", "application.properties");
    private static final Path PROD_YML = Path.of("src", "main", "resources", "application-prod.yml");

    @Test
    @DisplayName("dev 开启文档、只扫 controller 包")
    void devEnablesDocsWithNarrowScan() throws Exception {
        String props = Files.readString(UI_PROPS, StandardCharsets.UTF_8);
        assertTrue(props.contains("springdoc.api-docs.enabled=true"));
        assertTrue(props.contains("springdoc.swagger-ui.enabled=true"));
        assertTrue(props.contains("springdoc.packages-to-scan=com.mszlu.blog.controller"),
                "必须限定扫描包，否则内部 service/config 会被暴露进契约");
        assertTrue(props.contains("springdoc.swagger-ui.disable-swagger-default-url=true"),
                "Swagger UI 默认会去拉公网 petstore 示例，离线环境要关掉");
    }

    @Test
    @DisplayName("prod 默认关闭文档，且留了环境变量可临时开启")
    void prodDisablesDocsByDefault() throws Exception {
        String prod = Files.readString(PROD_YML, StandardCharsets.UTF_8);
        assertTrue(prod.contains("springdoc:"), "prod 必须显式声明 springdoc 段");
        // YAML 是嵌套结构，两处 enabled 都必须是同样的默认值
        assertEquals(2, countOccurrences(prod, "enabled: ${SPRINGDOC_ENABLED:false}"),
                "api-docs 与 swagger-ui 都要默认关闭并支持 SPRINGDOC_ENABLED 临时开启");
        assertTrue(prod.contains("api-docs:") && prod.contains("swagger-ui:"));
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int from = 0;
        while ((from = text.indexOf(needle, from)) >= 0) {
            count++;
            from += needle.length();
        }
        return count;
    }

    @Test
    @DisplayName("springdoc 没有把 XML 转换器带进 classpath（会让所有响应变 XML）")
    void xmlConverterNotOnClasspath() {
        // 这个坑在接入 Milvus SDK 时踩过：jackson-dataformat-xml 一旦进来，
        // Spring MVC 会注册排在 JSON 前面的 XML converter，@RestController 全线返回 XML。
        assertFalse(classPresent("com.fasterxml.jackson.dataformat.xml.XmlMapper"),
                "XML converter 回到 classpath 了，检查 pom 的 exclusion 是否被去掉");
        assertTrue(classPresent("io.swagger.v3.oas.models.OpenAPI"), "springdoc 依赖未生效");
    }

    @Test
    @DisplayName("文档元信息不为空")
    void openApiBeanIsUsable() {
        OpenAPI api = new OpenApiConfig().blogOpenApi();
        assertNotNull(api.getInfo());
        assertEquals("Celeste AI 日记伴侣 · API", api.getInfo().getTitle());
        assertFalse(api.getInfo().getDescription().isEmpty());
    }

    private static boolean classPresent(String name) {
        try {
            Class.forName(name);
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }
}
