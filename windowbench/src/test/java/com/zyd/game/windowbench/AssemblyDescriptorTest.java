package com.zyd.game.windowbench;

import org.junit.Assume;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.assertTrue;

/**
 * 发行包描述（{@code src/main/assembly/assembly.xml}）的回归。
 * <p>
 * 存在的理由：<b>assembly 的错误几乎都是静默的</b>，只有把包解开放到别的机器上才会发现。
 * 实测踩到两次，都在本类覆盖范围内：
 * <ol>
 *   <li><b>注释里出现连续两个减号</b>：XML 规范禁止，解析直接失败 ——
 *       而 {@code mvn package} 只有在跑到 assembly 那一步才报，前面几分钟的构建白等。
 *       写这行注释的动机还是"顺手写个命令行示例"，示例里必然有 {@code --file=} 这种写法；</li>
 *   <li><b>{@code <fileSet><directory>} 指向不存在的目录时被静默跳过</b>：
 *       实测把 {@code src/main/dist} 指到一个不存在的路径，构建<b>成功</b>、
 *       产出的包里没有启动脚本、也没有 {@code config/}，没有任何警告。
 *       这类包发出去之后表现是"解压出来少东西"，而人第一反应是怀疑下载不完整。</li>
 * </ol>
 * <p>
 * 所以这里守三件事：<b>能解析</b>、<b>注释里没有 {@code --}</b>、
 * <b>每个 fileSet 的目录都存在且脚本在位</b>。第三条尤其重要，因为它防的是"静默少文件"。
 *
 * <h2>为什么用 Assume 跳过生成目录的检查</h2>
 * {@code protoDescSetDirectory} 指向 {@code 业务服工程} 的 {@code target/generated-sources}，
 * 那是 mainserver 构建的产物。在一个干净检出上先跑本模块用例时它还不存在 ——
 * 那种情况不该判失败（不是描述文件写错了），但也必须<b>明确跳过</b>，
 * 不能悄悄放过：用 {@link Assume} 让"跳过"出现在报告里。
 */
public class AssemblyDescriptorTest {

    /** 发行包里脚本必须存在的那两个文件（Linux 与 Windows 各一个）。 */
    private static final List<String> REQUIRED_DIST_FILES = List.of("windowbench.sh", "windowbench.bat");

    /**
     * Maven 属性 → 本模块内的相对路径。测试里没有 Maven 的插值，只能自己映射；
     * 映射写错的表现是"检查了一个别的目录"，所以 {@link #PROPERTIES_NEEDING_MAINSERVER_BUILD}
     * 与"必须存在"的两类分开列。
     */
    private static final java.util.Map<String, String> PROPERTY_PATHS = java.util.Map.of(
            "${project.build.outputDirectory}", "target/classes",
            "${protoDescSetDirectory}", "../../server/pjc5-mainserver/target/generated-sources/proto_desc_set",
            "${protoMappingDirectory}", "../../server/pjc5-mainserver/target/generated-sources/proto_mapping");

    /**
     * 这些属性的目标目录由 {@code 业务服工程} 的构建产出，干净检出上还没有 ——
     * 那种情况跳过检查（用 {@code Assume}，让"跳过"出现在报告里），而不是判失败。
     */
    private static final List<String> PROPERTIES_NEEDING_MAINSERVER_BUILD =
            List.of("${protoDescSetDirectory}", "${protoMappingDirectory}");

    /**
     * 描述文件必须能解析，且注释里不能有 {@code --}。
     * <p>
     * 这两条合起来才够：解析失败只给一个偏移量，而"注释里有 {@code --}"这个原因
     * 需要人自己看出来（实测第一次就是看了半天偏移量）。
     */
    @Test
    public void descriptorParsesAndCommentsHaveNoDoubleDash() throws Exception {
        Path module = locateModuleRoot();
        Path descriptor = module.resolve("src/main/assembly/assembly.xml");
        assertTrue("发行包描述必须存在: " + descriptor, Files.isRegularFile(descriptor));

        String xml = Files.readString(descriptor, StandardCharsets.UTF_8);

        // 1) 逐条注释检查，报出行号 —— 比"解析失败 @56:35"好定位
        List<String> offending = new ArrayList<>();
        Matcher matcher = Pattern.compile("<!--(.*?)-->", Pattern.DOTALL).matcher(xml);
        while (matcher.find()) {
            if (matcher.group(1).contains("--")) {
                int line = (int) xml.substring(0, matcher.start()).chars().filter(c -> c == '\n').count() + 1;
                offending.add("第 " + line + " 行");
            }
        }
        assertTrue("XML 注释里不能出现连续两个减号（规范禁止，解析会直接失败）：" + offending
                + "。要写命令行示例请放到 README 或脚本注释里。", offending.isEmpty());

        // 2) 真的解析一遍：上面只查了 --，还有别的写法能让 XML 非法
        javax.xml.parsers.DocumentBuilderFactory factory = javax.xml.parsers.DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        try (java.io.InputStream in = Files.newInputStream(descriptor)) {
            factory.newDocumentBuilder().parse(in);
        }
    }

    /**
     * <b>每个 fileSet 的目录都必须存在</b> —— assembly 对不存在的目录是静默跳过的。
     * <p>
     * 这是本类里最值钱的一条：它把"构建成功但包里少东西"变成"用例失败"。
     */
    @Test
    public void everyFileSetDirectoryExists() throws Exception {
        Path module = locateModuleRoot();
        Path descriptor = module.resolve("src/main/assembly/assembly.xml");
        Assume.assumeTrue("找不到发行包描述，跳过", Files.isRegularFile(descriptor));
        String xml = Files.readString(descriptor, StandardCharsets.UTF_8);

        List<String> directories = new ArrayList<>();
        Matcher matcher = Pattern.compile("<directory>([^<]+)</directory>").matcher(xml);
        while (matcher.find()) {
            directories.add(matcher.group(1).trim());
        }
        assertTrue("描述文件里应当有 fileSet 的 <directory>（否则用例失去意义）", directories.size() >= 4);

        List<String> missing = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        List<String> unknownProperties = new ArrayList<>();
        for (String raw : directories) {
            String relative = raw;
            if (raw.startsWith("${")) {
                String mapped = PROPERTY_PATHS.get(raw);
                if (mapped == null) {
                    unknownProperties.add(raw);
                    continue;
                }
                relative = mapped;
            }
            Path resolved = module.resolve(relative).normalize();
            if (Files.isDirectory(resolved)) {
                continue;
            }
            if (raw.startsWith("${") && PROPERTIES_NEEDING_MAINSERVER_BUILD.contains(raw)) {
                skipped.add(raw);
            } else {
                missing.add(raw + " → " + resolved);
            }
        }

        assertTrue("描述文件里出现了本用例不认识的 Maven 属性（" + unknownProperties
                + "）—— 请把它加进 PROPERTY_PATHS，否则这个目录从来没被检查过",
                unknownProperties.isEmpty());
        assertTrue("这些 fileSet 目录不存在 —— assembly 会<b>静默跳过</b>它们，"
                + "产出的包里会少文件且没有任何警告: " + missing, missing.isEmpty());
        Assume.assumeTrue("业务服工程还没构建（" + skipped + "），跳过其生成目录的检查",
                skipped.isEmpty());
    }

    /**
     * 启动脚本必须在位。
     * <p>
     * 单列一条是因为"脚本丢了"是最容易被忽略的少文件：包能解压、jar 齐全、就是没法启动。
     * 而且这一条不依赖 mainserver，任何情况下都能查。
     */
    @Test
    public void launchScriptsArePresentAndShipped() throws Exception {
        Path module = locateModuleRoot();
        Path dist = module.resolve("src/main/dist");
        assertTrue("发行包脚本目录必须存在: " + dist, Files.isDirectory(dist));
        for (String name : REQUIRED_DIST_FILES) {
            Path script = dist.resolve(name);
            assertTrue("启动脚本必须在位: " + script, Files.isRegularFile(script));
            assertTrue("脚本不能是空文件: " + script, Files.size(script) > 0);
        }
        // 描述文件必须真的把它们打进包（而不是只放在源码树里）
        String xml = Files.readString(module.resolve("src/main/assembly/assembly.xml"), StandardCharsets.UTF_8);
        assertTrue("描述文件必须把 src/main/dist 打进发行包", xml.contains("src/main/dist"));
    }

    /**
     * 发行包内的相对路径必须与 {@link DistributionLayout} 的常量一致。
     * <p>
     * 这是打包侧与运行侧的<b>接口</b>：改了描述文件却忘了改常量（或反过来），
     * 表现就是"包里明明有 proto/，运行时却说找不到"。
     */
    @Test
    public void packagedPathsMatchRuntimeConstants() throws Exception {
        Path module = locateModuleRoot();
        String xml = Files.readString(module.resolve("src/main/assembly/assembly.xml"), StandardCharsets.UTF_8);
        assertTrue("描述文件里的描述符集合目录必须与 DistributionLayout 一致（"
                        + DistributionLayout.PROTO_DESC_SET + "）",
                xml.contains("<outputDirectory>" + DistributionLayout.PROTO_DESC_SET + "</outputDirectory>"));
        assertTrue("描述文件里的 cmd 映射目录必须覆盖 DistributionLayout.PROTO_MAPPING 所在目录（"
                        + DistributionLayout.PROTO_MAPPING + "）",
                xml.contains("<outputDirectory>proto/proto_mapping</outputDirectory>"));
        assertTrue("描述文件必须包含 config 目录（使用者放自备配置的地方）",
                Files.isDirectory(module.resolve("src/main/dist").resolve(DistributionLayout.CONFIG_DIR)));
    }

    /**
     * Linux 是主要目标：必须产出 {@code tar.gz}（zip 不保证保留 {@code .sh} 的可执行位）。
     */
    @Test
    public void formatsIncludeTarGzForLinux() throws Exception {
        Path module = locateModuleRoot();
        String xml = Files.readString(module.resolve("src/main/assembly/assembly.xml"), StandardCharsets.UTF_8);
        assertTrue("必须产出 tar.gz —— zip 不保证保留 .sh 的可执行位，Linux 上会变成"
                + "'Permission denied'", xml.contains("<format>tar.gz</format>"));
        assertTrue("也产出 zip，方便 Windows 上直接解压", xml.contains("<format>zip</format>"));
    }

    /**
     * 发行包里的 Linux 启动脚本必须是 LF。
     * <p>
     * 触发条件：在 Windows 上编辑 {@code src/main/dist/*.sh}（编辑器默认 CRLF），再打包分发。
     * 后果：shebang 变成 {@code #!/bin/bash\r}，Linux 上执行直接报
     * {@code /bin/bash^M: bad interpreter: No such file or directory}；而包内容、jar、权限位
     * 看起来全都正常 —— 2026-12-01 在 WSL 上实测踩到，才补上这条（见 {@code game-platform/.gitattributes}）。
     */
    @Test
    public void linuxLaunchScriptUsesLfLineEndings() throws IOException {
        Path dist = locateModuleRoot().resolve("src/main/dist");
        List<Path> scripts = new ArrayList<>();
        try (var walk = Files.walk(dist)) {
            walk.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(".sh"))
                    .forEach(scripts::add);
        }
        assertTrue("src/main/dist 下必须有 .sh（否则这条守卫空转）: " + dist, !scripts.isEmpty());

        List<String> withCr = new ArrayList<>();
        for (Path script : scripts) {
            for (byte b : Files.readAllBytes(script)) {
                if (b == '\r') {
                    withCr.add(script.getFileName().toString());
                    break;
                }
            }
        }
        assertTrue("Linux 启动脚本不能含 CR：CRLF 会让 shebang 变成 /bin/bash\\r，"
                + "执行时报 bad interpreter。用 LF 重存（git 侧见 game-platform/.gitattributes）：" + withCr,
                withCr.isEmpty());
    }

    /**
     * 从当前工作目录向上找模块根（含 {@code src/main/assembly/assembly.xml} 的目录）。
     */
    private static Path locateModuleRoot() {
        Path dir = java.nio.file.Paths.get("").toAbsolutePath().normalize();
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve("src/main/assembly/assembly.xml"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("从 " + java.nio.file.Paths.get("").toAbsolutePath()
                + " 向上找不到 src/main/assembly/assembly.xml");
    }
}
