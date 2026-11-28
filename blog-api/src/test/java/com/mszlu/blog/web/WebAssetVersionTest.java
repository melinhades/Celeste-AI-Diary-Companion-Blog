package com.mszlu.blog.web;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 静态资源指纹门禁。
 *
 * <p>这个项目前端零构建，没有打包器生成内容哈希，改完 {@code js/css} 只能靠人手工
 * 把页面里的 {@code ?v=} 改掉。漏改的后果很隐蔽：线上用户的浏览器继续用旧缓存，
 * 本地怎么看都是好的——手测永远发现不了，只能等用户反馈"功能没生效"。</p>
 *
 * <p>两条判据，零误报：</p>
 * <ol>
 *   <li>每个 {@code js/css} 引用都必须带 {@code ?v=}，否则该文件永久缓存；</li>
 *   <li>同一资源在所有页面里的版本号必须一致，防止"只升了部分页面"——那种情况下
 *       一半用户刷新到新代码、另一半还是旧的，排查时极难复现。</li>
 * </ol>
 */
class WebAssetVersionTest {

    /** surefire 的工作目录是模块根（blog-api），前端在兄弟目录 */
    private static final Path UI_DIR = Paths.get("..", "blog-ui");
    private static final Pattern REF = Pattern.compile("(?:src|href)=\"((?:js|css)/[^\"]+)\"");
    private static final String VER_MARK = "?v=";

    @Test
    @DisplayName("js/css 引用必须带版本号，且同一资源在各页面的版本号一致")
    void assetReferences_mustCarryConsistentVersion() throws IOException {
        Assumptions.assumeTrue(Files.isDirectory(UI_DIR), "未找到 blog-ui 目录，跳过该门禁");

        List<String> noVersion = new ArrayList<>();
        // 资源路径 -> 版本号 -> 出现该版本的页面集合
        Map<String, Map<String, Set<String>>> versions = new TreeMap<>();

        List<Path> pages;
        try (Stream<Path> stream = Files.list(UI_DIR)) {
            pages = stream.filter(p -> p.toString().endsWith(".html")).toList();
        }

        for (Path page : pages) {
            String html = Files.readString(page, StandardCharsets.UTF_8);
            Matcher m = REF.matcher(html);
            while (m.find()) {
                String ref = m.group(1);
                int q = ref.indexOf(VER_MARK);
                if (q < 0) {
                    noVersion.add(page.getFileName() + " -> " + ref);
                    continue;
                }
                String assetPath = ref.substring(0, q);
                String version = ref.substring(q + VER_MARK.length());
                versions.computeIfAbsent(assetPath, k -> new TreeMap<>())
                        .computeIfAbsent(version, k -> new TreeSet<>())
                        .add(page.getFileName().toString());
            }
        }

        List<String> inconsistent = new ArrayList<>();
        versions.forEach((assetPath, byVersion) -> {
            if (byVersion.size() > 1) {
                inconsistent.add(assetPath + " 存在 " + byVersion.size() + " 个版本 " + byVersion);
            }
        });

        String report = "缺版本号 " + noVersion.size() + " 处：" + noVersion
                + "\n版本号不一致 " + inconsistent.size() + " 个：" + inconsistent;
        assertTrue(noVersion.isEmpty() && inconsistent.isEmpty(), report);
    }
}
