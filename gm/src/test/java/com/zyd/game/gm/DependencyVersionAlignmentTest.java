package com.zyd.game.gm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/**
 * 守卫：根 pom 与四个 Spring Boot 模块（gm / loginserver / paymentserver / control-plane）的共享依赖必须保持同一对齐基线。
 *
 * <p><b>为什么需要它</b>：Boot 模块不继承 game-platform 父 pom，双方各自通过
 * {@code dependencyManagement} 或 Boot 父 BOM 决定版本。2026-12-24 曾出现同一仓库同时解析
 * Jedis 5.2.0 / 8.0.2、Gson 2.8.9 / 2.14.0、HikariCP 6.3.3 / 7.1.0、error_prone_annotations
 * 2.48.0 / 2.50.0 的双版本问题；2026-12-30 又发现 control-plane 漏配覆盖，解析出 Jackson 3.1.9、
 * Objenesis 3.3、Gson 2.14.0、error_prone_annotations 2.48.0 与 android-json 等旧危害版本；
 * 单看某个模块的构建日志看不出来，只在跨模块比对依赖树时暴露。
 *
 * <p><b>为什么写死基线</b>：Boot 父 BOM 管理的版本（Jedis / Gson / HikariCP）不在本仓库文本里，
 * 只能通过「Boot 父版本 + 根 pom 期望值」共同确定。硬编码是刻意的：升级共享依赖或 Boot 父版本时，
 * 必须重新核对根模块与三个 Boot 模块的实际解析结果，并同步更新这里的基线，避免只改一侧。
 *
 * <p><b>失效条件</b>：如果将来 Boot 模块改为继承 game-platform 父 pom（或共用同一 BOM），
 * 这条守卫就失去意义，应删除而不是留着空转。
 */
class DependencyVersionAlignmentTest {

    /** Boot 父版本：升级它时必须重新核对 Boot BOM 对共享依赖的治理版本。 */
    private static final String EXPECTED_BOOT_PARENT = "4.2.1";

    /** gRPC 版本：根 pom 属性与 Boot 模块覆盖属性必须一致（Boot BOM 治理 1.84.1）。 */
    private static final String EXPECTED_GRPC = "1.86.0";

    /** 根 pom 管理的共享依赖（Jedis / Gson / HikariCP 同时对应 Boot 4.2.1 BOM 的实际解析值）。 */
    private static final Map<String, String> ROOT_MANAGED_EXPECTED = Map.of(
            "redis.clients:jedis", "8.0.2",
            "com.google.code.gson:gson", "2.15.0",
            "com.zaxxer:HikariCP", "7.1.0",
            "com.google.guava:guava", "33.8.0-android",
            "com.google.errorprone:error_prone_annotations", "2.54.0");

    /** 四个 Boot 模块各自显式管理的依赖（Boot BOM 不治理或需要覆盖的项）。 */
    private static final Map<String, String> BOOT_MANAGED_EXPECTED = Map.of(
            "com.google.guava:guava", "33.8.0-android",
            "com.google.code.gson:gson", "2.15.0",
            "com.google.errorprone:error_prone_annotations", "2.54.0",
            "org.objenesis:objenesis", "3.6");

    private static final String EXPECTED_JACKSON_BOM = "3.1.10";

    private static final List<String> BOOT_POMS = List.of(
            "pom.xml",
            "../loginserver/pom.xml",
            "../paymentserver/pom.xml",
            "../control-plane/pom.xml");

    @Test
    void rootManagedVersionsMatchAlignmentBaseline() throws Exception {
        Pom root = Pom.parse(new File("../pom.xml"));
        assertEquals(EXPECTED_GRPC, root.properties().get("grpc.version"),
                "根 pom 的 grpc.version 偏离对齐基线");
        for (Map.Entry<String, String> entry : ROOT_MANAGED_EXPECTED.entrySet()) {
            String actual = root.managed().get(entry.getKey());
            assertNotNull(actual, "根 pom 必须管理共享依赖 " + entry.getKey()
                    + "（否则各模块会按传递依赖各自解析）；升级时请同时核对四个 Boot 模块并更新本守卫");
            assertEquals(entry.getValue(), actual,
                    "根 pom 管理的 " + entry.getKey() + " 偏离对齐基线；"
                            + "升级共享依赖时必须与四个 Boot 模块（含 Boot 父 BOM）一起核对并更新本守卫");
        }
    }

    @Test
    void bootModulesShareParentAndAlignedManagedVersions() throws Exception {
        Pom root = Pom.parse(new File("../pom.xml"));
        Map<String, String> rootManaged = root.managed();

        for (String path : BOOT_POMS) {
            Pom boot = Pom.parse(new File(path));
            assertEquals(EXPECTED_BOOT_PARENT, boot.parentVersion(),
                    path + " 的 Spring Boot 父版本偏离对齐基线；升级 Boot 父版本必须重新核对 "
                            + "Jedis / Gson / HikariCP 等 BOM 治理版本与根 pom 是否一致，再更新本守卫");

            for (Map.Entry<String, String> entry : BOOT_MANAGED_EXPECTED.entrySet()) {
                String actual = boot.managed().get(entry.getKey());
                assertNotNull(actual, path + " 必须显式管理 " + entry.getKey()
                        + "（Boot 父 BOM 不治理或需要压过其传递版本）");
                assertEquals(entry.getValue(), actual,
                        path + " 管理的 " + entry.getKey() + " 偏离对齐基线");
            }

            String jacksonBom = boot.properties().get("jackson-bom.version");
            assertEquals(EXPECTED_JACKSON_BOM, jacksonBom,
                    path + " 的 jackson-bom.version 偏离对齐基线；安全补丁升级时四个模块必须同步");

            String grpcVersion = boot.properties().get("grpc-java.version");
            assertEquals(EXPECTED_GRPC, grpcVersion,
                    path + " 必须用 grpc-java.version 覆盖 Boot BOM 的 gRPC 版本，与根 pom 保持一致");

            for (String key : ROOT_MANAGED_EXPECTED.keySet()) {
                String bootExplicit = boot.managed().get(key);
                if (bootExplicit != null) {
                    assertEquals(rootManaged.get(key), bootExplicit,
                            path + " 显式管理的 " + key + " 必须与根 pom 一致，避免同一仓库解析出两套版本");
                }
            }
        }
    }

    /** 只读取本守卫需要的 pom 文本：parent 版本、properties、dependencyManagement。 */
    private record Pom(String parentVersion, Map<String, String> properties, Map<String, String> managed) {

        static Pom parse(File pom) throws Exception {
            assertTrue(pom.isFile(), "找不到 " + pom.getAbsolutePath()
                    + "；本用例假定 surefire 的工作目录是 gm 模块根目录");

            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            // 关闭外部实体：pom 里没有 DTD，离线构建时解析器不应尝试访问网络。
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            Document document = factory.newDocumentBuilder().parse(pom);
            Element project = document.getDocumentElement();

            String parentVersion = null;
            Map<String, String> properties = new LinkedHashMap<>();
            Map<String, String> managed = new LinkedHashMap<>();

            for (Element child : children(project)) {
                switch (child.getNodeName()) {
                    case "parent" -> parentVersion = childText(child, "version");
                    case "properties" -> {
                        for (Element property : children(child)) {
                            properties.put(property.getNodeName(), property.getTextContent().trim());
                        }
                    }
                    case "dependencyManagement" -> {
                        Element dependencies = firstChild(child, "dependencies");
                        if (dependencies != null) {
                            for (Element dependency : children(dependencies)) {
                                if (!"dependency".equals(dependency.getNodeName())) {
                                    continue;
                                }
                                String groupId = childText(dependency, "groupId");
                                String artifactId = childText(dependency, "artifactId");
                                String version = childText(dependency, "version");
                                if (groupId != null && artifactId != null && version != null) {
                                    managed.put(groupId + ":" + artifactId, resolve(version, properties));
                                }
                            }
                        }
                    }
                    default -> {
                        // 其它段与本守卫无关
                    }
                }
            }
            return new Pom(parentVersion, properties, managed);
        }

        private static String resolve(String value, Map<String, String> properties) {
            String resolved = value;
            Pattern placeholder = Pattern.compile("\\$\\{([^}]+)}");
            for (int i = 0; i < 8; i++) {
                Matcher matcher = placeholder.matcher(resolved);
                if (!matcher.find()) {
                    return resolved;
                }
                String replacement = properties.get(matcher.group(1));
                if (replacement == null) {
                    return resolved;
                }
                resolved = matcher.replaceFirst(Matcher.quoteReplacement(replacement));
            }
            return resolved;
        }

        private static String childText(Element parent, String name) {
            Element child = firstChild(parent, name);
            return child == null ? null : child.getTextContent().trim();
        }

        private static Element firstChild(Element parent, String name) {
            for (Element child : children(parent)) {
                if (name.equals(child.getNodeName())) {
                    return child;
                }
            }
            return null;
        }

        private static List<Element> children(Element parent) {
            List<Element> result = new ArrayList<>();
            for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
                if (node.getNodeType() == Node.ELEMENT_NODE) {
                    result.add((Element) node);
                }
            }
            return result;
        }
    }
}
