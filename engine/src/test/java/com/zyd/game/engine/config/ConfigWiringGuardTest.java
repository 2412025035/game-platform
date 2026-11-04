package com.zyd.game.engine.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

/**
 * 守住"配置项真的有人读"：{@link EngineConfig} 的每个公开访问器都必须有调用点。
 *
 * <p>
 * <b>为什么需要它（2026-10-13 实测发现的四个死配置）</b>：{@code EngineConfigYaml} 有字段、
 * {@code engine.yaml} 里有键、{@code EngineConfigFile} 也登记了归属 ——
 * 但<b>没有任何代码读它们</b>。当时实测到四个：
 * {@code tcpChannelWriteWorkersNum} / {@code tcpChannelWriteQueueLength} /
 * {@code print.validInput} / {@code print.dropInput}（已删除）。
 * 这类"配了不生效"不会报错，只是让人以为改配置能改变行为 —— 与 IP 黑白名单、
 * {@code transportEngine.className}、{@code handler.yaml} 的 {@code clazz} 是同一类缺陷。
 *
 * <p>
 * <b>为什么现有的两条守卫挡不住它</b>：
 * {@code EngineConfigFileTest} 只保证"字段 ↔ 归属表 ↔ 模板键"三者一致，
 * 而一个键可以既登记了归属、又写在模板里、却<b>没人读</b> —— 那正是当时的状态。
 *
 * <p>
 * <b>判据</b>：访问器必须被"点号调用"（{@code .getName(}）或"方法引用"（{@code ::name}）
 * 命中；只在声明处出现、或只在 javadoc 的 {@code @link} 里出现，都算没人读。
 * <b>声明文件自身不算调用点</b>（每个访问器都有一行 {@code return engineConfig.getX();}，
 * 那是自我转发）—— 2026-10-13 补上这条，因为实测 {@code getHost()} / {@code getOtherConfigPath()}
 * 正是靠那一行"通过"的：前者恒为通配地址、后者全仓无人使用。
 * <b>已知局限</b>：javadoc 里的 {@code {@code x.getName()}} 会被算作调用点（文本匹配无法区分）。
 * 这是刻意的取舍 —— 宁可漏报，也不要为了这点精度去解析 Java 语法。
 *
 * <p>
 * <b>敏感性验证（1:1，实测）</b>：给 {@code EngineConfig} 加一个没人读的访问器
 * （例如 {@code public int getProbe() { return 0; }}）→ 本用例报出 {@code getProbe}。
 *
 * <p>
 * <b>并发约定</b>：只读源码文件，JUnit 默认单线程。
 */
public class ConfigWiringGuardTest {

    /** surefire 的工作目录是模块目录，源码根相对它。 */
    private static final String MAIN_ROOT = "src/main/java";
    private static final String TEST_ROOT = "src/test/java";

    private static final File CONFIG_SOURCE = new File(
            MAIN_ROOT + "/com/zyd/game/engine/config/EngineConfig.java");

    /** 公开访问器：{@code getXxx()} / {@code isXxx()} / {@code enableXxx()}。 */
    private static final Pattern ACCESSOR = Pattern.compile(
            "(?m)^\\s*public\\s+(?:static\\s+)?[\\w<>, ?\\.\\[\\]]+\\s+(get\\w+|is\\w+|enable\\w+)\\s*\\(\\s*\\)");

    @Test
    public void everyConfigAccessorIsReadSomewhere() throws IOException {
        assertTrue("找不到 EngineConfig 源码（工作目录=" + new File(".").getAbsolutePath() + "）："
                + CONFIG_SOURCE.getAbsolutePath(), CONFIG_SOURCE.isFile());

        String configSource = new String(Files.readAllBytes(CONFIG_SOURCE.toPath()), StandardCharsets.UTF_8);
        TreeSet<String> accessors = new TreeSet<String>();
        Matcher matcher = ACCESSOR.matcher(configSource);
        while (matcher.find()) {
            accessors.add(matcher.group(1));
        }
        // 正则失效（例如访问器换成了别的命名前缀）会让下面的断言空转通过，所以先自检
        assertTrue("没有从 EngineConfig 里扫到任何访问器，说明正则或源码路径已失效", accessors.size() >= 10);

        List<File> sources = new ArrayList<File>();
        collect(new File(MAIN_ROOT), sources);
        collect(new File(TEST_ROOT), sources);
        StringBuilder all = new StringBuilder();
        for (File source : sources) {
            // 跳过声明文件本身：EngineConfig 里每个访问器都有一行 `return engineConfig.getX();` ——
            // 那是**自我转发**，不是"有人在用这个配置项"。把它算作调用点会让本用例形同虚设
            // （实测：`getHost()` / `getOtherConfigPath()` 正是靠这一行"通过"的，
            // 而前者恒为通配地址、后者全仓无人使用）。
            if (source.getName().equals(CONFIG_SOURCE.getName())) {
                continue;
            }
            all.append(new String(Files.readAllBytes(source.toPath()), StandardCharsets.UTF_8)).append('\n');
        }

        List<String> unread = new ArrayList<String>();
        for (String accessor : accessors) {
            // 点号调用或方法引用才算"有人读"；声明处（`public int getX()`）与
            // javadoc 的 `{@link #getX()}` 都不会命中。
            Pattern call = Pattern.compile("\\." + accessor + "\\s*\\(|::" + accessor + "\\b");
            if (!call.matcher(all).find()) {
                unread.add(accessor);
            }
        }

        assertEquals("以下 EngineConfig 访问器全仓零调用点 —— 要么接上它（真的读配置），"
                        + "要么删掉键（连同 EngineConfigYaml 字段、EngineConfigFile 归属、模板里的那一行）："
                        + unread,
                new ArrayList<String>(), unread);
    }

    private static void collect(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                collect(child, out);
            } else if (child.getName().endsWith(".java")) {
                out.add(child);
            }
        }
    }
}
