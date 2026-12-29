package com.zyd.game.gm;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;
import org.yaml.snakeyaml.Yaml;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 部署包（{@code src/main/assembly/assembly.xml} + {@code tools/}）的回归。
 *
 * <p><b>为什么需要它</b>：部署包不是 Java 代码，编译期与用例都不会碰它 —— 它坏掉的方式是
 * 「打出来的 zip 里少了 web/」「脚本里多了一个中文字符被 cmd 按 OEM 代码页读成乱码」
 * 「assembly.xml 注释里写了连续两个减号导致解析失败」。这些都要等到有人真的去部署才发现，
 * 而那时手上通常只有一台没有仓库的机器。所以把最容易回归的约定变成用例：
 *
 * <ul>
 * <li>描述文件里引用的每个目录都真实存在（少一个就打出半个包）；</li>
 * <li>脚本与模板统一在模块根的 {@code tools/}，且被打包映射到 {@code bin/} 与包根；</li>
 * <li>描述文件注释里没有连续两个减号（XML 硬限制，解析失败）；</li>
 * <li>{@code .bat} 是纯 ASCII（cmd 按 OEM 代码页读，中文会毁掉脚本）；</li>
 * <li>{@code .sh} 没有 CRLF（Windows 上编辑后拷到 Linux 会报 bad interpreter）；</li>
 * <li>配置模板是合法 YAML 且带操作员表与 CORS 键（模板坏了等于部署第一步就失败）。</li>
 * </ul>
 *
 * <p><b>失效条件</b>：部署包改成 Docker / 系统包管理器发布时，这些约定换成对应的镜像检查，
 * 本用例应随描述文件一起删除，而不是留着空转。
 */
class DeployKitTest {

    private static final Path MODULE = Path.of("").toAbsolutePath();

    private static final Path DESCRIPTOR = MODULE.resolve("src/main/assembly/assembly.xml");

    private static final Path TOOLS = MODULE.resolve("tools");

    @Test
    void descriptorReferencesExistingDirectories() throws Exception {
        Document document = parse(DESCRIPTOR);
        NodeList directories = document.getElementsByTagName("directory");
        assertTrue(directories.getLength() > 0, "描述文件里没有任何 <directory>：包会是空的");

        List<String> missing = new ArrayList<>();
        for (int i = 0; i < directories.getLength(); i++) {
            String value = directories.item(i).getTextContent().trim();
            if (value.isEmpty() || value.contains("${") || value.replace('\\', '/').contains("target/")) {
                // 属性占位符在测试期没有 Maven 上下文，跳过；它们指向 target/ 下的构建产物。
                // 兄弟模块的 target/ 产物（如 gm-web/target/dist）由前端构建在 generate-resources
                // 生成，只有全量反应堆构建才有；mvn -pl gm test 单独跑时不存在。
                continue;
            }
            Path resolved = MODULE.resolve(value).normalize();
            if (!Files.isDirectory(resolved)) {
                missing.add(value + " -> " + resolved);
            }
        }
        assertTrue(missing.isEmpty(), "描述文件引用了不存在的目录（打出来的包会缺内容）：" + missing);
    }

    @Test
    void descriptorMapsToolsIntoThePackage() throws Exception {
        String xml = Files.readString(DESCRIPTOR, StandardCharsets.UTF_8);
        // 脚本统一放模块根的 tools/；打包映射成 bin/ 与包根。这条约定变了要同步文档与脚本。
        assertTrue(xml.contains("<directory>tools/bin</directory>"),
                "脚本必须来自 tools/bin（源码树里不埋进 src/main/dist）");
        assertTrue(xml.contains("<directory>tools</directory>"),
                "配置模板 / nginx 样例 / README 必须来自 tools/");
        // 脚本里写死 gm.jar，不写版本号：改名这条一旦丢了，部署包里的脚本全部找不到 jar。
        assertTrue(xml.contains("<destName>gm.jar</destName>"),
                "部署包必须把后端 jar 改名成 gm.jar（启动脚本按这个名字找）");
        assertTrue(xml.contains("../gm-web/target/dist"),
                "部署包要带上前端产物 web/（单机解压即用）；拆开部署时再单独拷 web/");
    }

    @Test
    void descriptorCommentsDoNotContainDoubleHyphen() throws Exception {
        // XML 注释里出现连续两个减号会直接解析失败；解析器报的是偏移量，定位很痛苦。
        // 先自己查一遍，给出「哪一段注释」这种能直接改的信息。
        String xml = Files.readString(DESCRIPTOR, StandardCharsets.UTF_8);
        Matcher matcher = Pattern.compile("<!--(.*?)-->", Pattern.DOTALL).matcher(xml);
        while (matcher.find()) {
            assertFalse(matcher.group(1).contains("--"),
                    "XML 注释里不能出现连续两个减号（会解析失败）：" + matcher.group(1));
        }
        // 能解析本身就是一条断言：注释写坏时上一行会先失败，这里兜住其它语法问题。
        assertNotNull(parse(DESCRIPTOR));
    }

    @Test
    void batScriptsAreAsciiOnly() throws Exception {
        // 实测踩过：cmd 按 OEM 代码页读 .bat，脚本里的中文会变成乱码，
        // 甚至撑破引号导致命令被截断。所以 .bat 只允许 ASCII，说明写在 README 里。
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(TOOLS)) {
            for (Path file : walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".bat"))
                    .toList()) {
                for (byte value : Files.readAllBytes(file)) {
                    if (value < 0) {
                        offenders.add(MODULE.relativize(file).toString());
                        break;
                    }
                }
            }
        }
        assertTrue(offenders.isEmpty(), "这些 .bat 里有非 ASCII 字节（cmd 会读成乱码）：" + offenders);
    }

    @Test
    void shellScriptsUseUnixLineEndings() throws Exception {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(TOOLS)) {
            for (Path file : walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".sh"))
                    .toList()) {
                String text = Files.readString(file, StandardCharsets.UTF_8);
                if (text.contains("\r")) {
                    offenders.add(MODULE.relativize(file).toString());
                }
            }
        }
        assertTrue(offenders.isEmpty(), "这些 .sh 是 CRLF（Linux 上会报 bad interpreter）：" + offenders);
    }

    @Test
    void launchersPointAtThePackagedJarAndExternalConfig() throws Exception {
        String bat = Files.readString(TOOLS.resolve("bin/gm.bat"), StandardCharsets.UTF_8);
        String sh = Files.readString(TOOLS.resolve("bin/gm.sh"), StandardCharsets.UTF_8);
        for (String script : List.of(bat, sh)) {
            assertTrue(script.contains("gm.jar"), "启动脚本必须指向部署包里的 gm.jar");
            assertTrue(script.contains("--spring.config.additional-location=file:conf/"),
                    "启动脚本必须加载 conf/ 下的外部配置（否则操作员表无处可填）");
        }

        // 部署工具必须走 Boot loader：fat jar 里没有可直接 -cp 启动的类路径。
        String toolBat = Files.readString(TOOLS.resolve("bin/gm-tool.bat"), StandardCharsets.UTF_8);
        String toolSh = Files.readString(TOOLS.resolve("bin/gm-tool.sh"), StandardCharsets.UTF_8);
        for (String script : List.of(toolBat, toolSh)) {
            assertTrue(script.contains("-Dloader.main=com.zyd.game.gm.tools.GmDeploy"),
                    "部署工具脚本必须指定 loader.main=GmDeploy");
            assertTrue(script.contains("org.springframework.boot.loader.launch.PropertiesLauncher"),
                    "部署工具脚本必须走 PropertiesLauncher");
        }
    }

    @Test
    void configTemplateIsValidYamlWithOperatorTableAndCors() throws Exception {
        Path template = TOOLS.resolve("conf/application.yml.example");
        assertTrue(Files.isRegularFile(template), "缺少配置模板：" + template);

        Object loaded = new Yaml().load(Files.readString(template, StandardCharsets.UTF_8));
        assertTrue(loaded instanceof Map, "配置模板必须是 YAML 映射，实际：" + loaded);

        Map<?, ?> gm = (Map<?, ?>) ((Map<?, ?>) loaded).get("gm");
        assertNotNull(gm, "模板里必须有 gm 段");

        Map<?, ?> security = (Map<?, ?>) gm.get("security");
        assertNotNull(security, "模板里必须有 gm.security 段");

        List<?> operators = (List<?>) security.get("operators");
        assertNotNull(operators, "模板必须给出操作员表示例（缺了进程拒绝启动）");
        assertEquals(1, operators.size(), "示例一个操作员就够，多了会让人以为要照抄");
        Map<?, ?> operator = (Map<?, ?>) operators.get(0);
        assertEquals("ops", operator.get("username"));
        String password = String.valueOf(operator.get("password"));
        assertTrue(password.startsWith("{bcrypt}"),
                "password 必须是带 {bcrypt} 前缀的摘要占位符，实际：" + password);
        assertTrue(password.contains("REPLACE"),
                "占位符要显式提示替换，避免把示例摘要原样用到生产");

        Map<?, ?> cors = (Map<?, ?>) security.get("cors");
        assertNotNull(cors, "模板必须给出 cors.allowed-origins（跨域部署时唯一的配置入口）");
        assertTrue(cors.get("allowed-origins") instanceof List, "allowed-origins 必须是列表");
    }

    @Test
    void nginxSampleProxiesApiToTheBackend() throws Exception {
        String conf = Files.readString(TOOLS.resolve("nginx/gm.conf.example"), StandardCharsets.UTF_8);
        assertTrue(conf.contains("proxy_pass http://127.0.0.1:17000"),
                "nginx 样例必须把 /api 反代到后端默认地址");
        assertTrue(conf.contains("root "), "nginx 样例必须指向静态站点目录");
        assertTrue(conf.contains("try_files"), "单页应用刷新子路径要回 index.html");
    }

    private static Document parse(Path xml) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        // 关闭外部实体：描述文件没有 DTD，解析器不该去访问网络（离线构建会卡住）。
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return factory.newDocumentBuilder().parse(new File(xml.toString()));
    }
}
