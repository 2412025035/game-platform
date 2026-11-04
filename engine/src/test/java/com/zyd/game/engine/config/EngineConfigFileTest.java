package com.zyd.game.engine.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.util.YamlHelper;

/**
 * 守住"配置按子系统拆成多个文件"这件事：归属表完整、模板不串文件、同名工作区文件能覆盖。
 *
 * <p>
 * <b>为什么需要它</b>（拆分配置带来的三个真实风险）：
 * <ul>
 * <li><b>归属表漏登记</b>：往 {@link EngineConfigYaml} 加了字段却没说它属于哪个文件 ——
 * 于是这个配置项"写哪个文件都行、也没人提醒"，拆分就退化成"文件多了几个"；</li>
 * <li><b>模板串文件</b>：把 {@code messageHandlerFactory} 的示例留在 engine.yaml 里 ——
 * 读配置的人会以为处理器表就该写在那；</li>
 * <li><b>覆盖不生效</b>：工作区里的同名文件读不到（路径拼错）—— 现象是"改了配置没生效"，
 * 正是本仓库反复强调要避免的静默失败。</li>
 * </ul>
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；改系统属性前后在 {@link #restoreProperties()} 里还原。
 */
public class EngineConfigFileTest {

    private static final String CONFIG_PATH_PROPERTY = SystemPropertyKeys.CONFIG_PATH;
    private static final String WORKSPACE_PATH_PROPERTY = SystemPropertyKeys.WORKSPACE_CONFIG_PATH;

    private String originalConfigPath;
    private String originalWorkspacePath;

    @Before
    public void saveProperties() {
        originalConfigPath = System.getProperty(CONFIG_PATH_PROPERTY);
        originalWorkspacePath = System.getProperty(WORKSPACE_PATH_PROPERTY);
    }

    @After
    public void restoreProperties() {
        restore(CONFIG_PATH_PROPERTY, originalConfigPath);
        restore(WORKSPACE_PATH_PROPERTY, originalWorkspacePath);
    }

    private static void restore(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    /**
     * {@link EngineConfigYaml} 的每个字段都必须被<b>恰好一个</b> {@link EngineConfigFile} 拥有。
     * <p>
     * 敏感性验证：给 {@code EngineConfigYaml} 加一个没登记归属的字段（例如
     * {@code private int probe;}）→ 本用例报出该字段名。
     */
    @Test
    public void everyEngineConfigFieldIsOwnedByExactlyOneFile() {
        List<String> unowned = new ArrayList<String>();
        Set<String> owned = new TreeSet<String>();
        for (Field field : EngineConfigYaml.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                continue;
            }
            String name = field.getName();
            if (EngineConfigFile.ownerOf(name) == null) {
                unowned.add(name);
            } else {
                owned.add(name);
            }
        }
        if (!unowned.isEmpty()) {
            fail("EngineConfigYaml 里有字段没有被任何配置文件登记归属：" + unowned
                    + System.lineSeparator()
                    + "判据：拆分配置之后「哪个键写进哪个文件」必须能回答。"
                    + "请把它加进 EngineConfigFile 里对应文件（新增字段 + 更新 EngineConfigFile.keys()）。");
        }
        assertEquals("归属表覆盖的键数应与 EngineConfigYaml 的字段数一致（不多不少）",
                countEngineConfigFields(), owned.size());
    }

    /**
     * 随包发布的 5 个模板文件里，只能出现"属于自己的键"。
     * <p>
     * 敏感性验证：把 {@code serverObserver} 的示例挪进 engine.yaml → 本用例报出
     * {@code engine.yaml 里出现了不属于它的键：[serverObserver]}。
     */
    @Test
    public void shippedTemplatesOnlyContainTheirOwnKeys() throws Exception {
        Path configDir = findConfigResourceDir();
        StringBuilder problems = new StringBuilder();
        for (EngineConfigFile file : EngineConfigFile.values()) {
            Path template = configDir.resolve(file.fileName());
            if (!Files.isRegularFile(template)) {
                problems.append(System.lineSeparator()).append("  [缺文件] ").append(file.fileName());
                continue;
            }
            Map<String, Object> values = YamlHelper.loadYamlMap(template.toString());
            if (values == null || values.isEmpty()) {
                continue;
            }
            Set<String> foreign = new LinkedHashSet<String>();
            for (String key : values.keySet()) {
                EngineConfigFile owner = EngineConfigFile.ownerOf(key);
                if (owner != file) {
                    foreign.add(key + "(属于 " + (owner == null ? "未知" : owner.fileName()) + ")");
                }
            }
            if (!foreign.isEmpty()) {
                problems.append(System.lineSeparator()).append("  ").append(file.fileName())
                        .append(" 里出现了不属于它的键：").append(foreign);
            }
        }
        if (problems.length() > 0) {
            fail("模板文件与归属表不一致：" + problems + System.lineSeparator()
                    + "判据：一个文件只放它自己那一段 —— 否则读配置的人会以为这段就该写在这里。");
        }
    }

    /**
     * 每个文件都能被工作区目录里的<b>同名</b>文件覆盖（这就是"分文件 + 各自覆盖"）。
     * <p>
     * 做法：配置目录里写 {@code engine.yaml}(端口 1111) + {@code observer.yaml}(观察者 A)；
     * 工作区目录里写同名两个文件，分别改成端口 2222、观察者 B —— 覆盖必须都生效。
     */
    @Test
    public void eachFileIsOverriddenByTheSameNameInWorkspaceDir() throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-config-base");
        Path workspaceDir = Files.createTempDirectory("engine-config-workspace");
        write(baseDir.resolve("engine.yaml"), "tcpServerPort: 1111\n");
        write(baseDir.resolve("observer.yaml"), "serverObserver:\n  className: \"com.example.FromBase\"\n");
        write(workspaceDir.resolve("engine.yaml"), "tcpServerPort: 2222\n");
        write(workspaceDir.resolve("observer.yaml"), "serverObserver:\n  className: \"com.example.FromWorkspace\"\n");

        EngineConfig config = loadConfig(baseDir, workspaceDir);

        assertEquals("工作区的 engine.yaml 应覆盖配置目录里的同名文件", 2222, config.getTCPSeverPort());
        assertEquals("工作区的 observer.yaml 应覆盖配置目录里的同名文件",
                "com.example.FromWorkspace", config.getServerObserverClassName());
    }

    /**
     * 旧版单文件覆盖（{@code workspace.yaml}）<b>不再生效，且启动失败</b>（2026-10-26 改）。
     * <p>
     * 判据：三个方向里只有"失败"不会丢配置 ——
     * 继续读会让"配置按文件划分归属"自相矛盾（用户已拍板不再考虑旧部署）；
     * 静默不读会让那些覆盖凭空消失（现象是"改了配置没生效"）；
     * 失败则把"该搬什么、搬到哪"直接写进报错。
     * <p>
     * 这条守住"旧文件一旦存在就必须有人处理"：删掉这个判断之后，{@code workspace.yaml}
     * 会被静默忽略，而用例 {@link #legacyWorkspaceYamlFailsStartup} 会红。
     */
    @Test
    public void legacyWorkspaceYamlFailsStartup() throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-config-base");
        Path workspaceDir = Files.createTempDirectory("engine-config-workspace");
        write(baseDir.resolve("engine.yaml"), "tcpServerPort: 1111\n");
        write(workspaceDir.resolve("workspace.yaml"), "tcpServerPort: 3333\n");

        String message = startupFailureMessage(baseDir, workspaceDir);

        assertTrue("必须点名那个旧文件，实际：" + message, message.contains("workspace.yaml"));
        assertTrue("必须指明该拆到哪些文件，实际：" + message,
                message.contains("engine.yaml") && message.contains("observer.yaml"));
        assertTrue("必须点出检测到的键（否则不知道该搬什么），实际：" + message,
                message.contains("tcpServerPort"));
    }

    /**
     * 把某段配置写进"不属于它"的文件：<b>启动失败</b>（2026-10-26 由"生效 + 告警"改为失败）。
     * <p>
     * 判据：配置拆成 5 个文件后，"哪个键归哪个文件"是读配置的人判断边界的唯一依据；
     * 允许放错就只剩文档里的约定，而下一个人照自己那份文件改，改的是另一份的内容。
     * <p>
     * 断言的是失败消息里<b>同时</b>点名放错的文件、键、和它该去的文件 ——
     * 只说"放错了"而不说"该放哪"，等于让人自己去翻归属表。
     */
    @Test
    public void foreignKeyInTheWrongFileFailsStartup() throws Throwable {
        Path baseDir = Files.createTempDirectory("engine-config-base");
        Path workspaceDir = Files.createTempDirectory("engine-config-workspace");
        write(baseDir.resolve("engine.yaml"),
                "tcpServerPort: 1111\nserverObserver:\n  className: \"com.example.InWrongFile\"\n");

        String message = startupFailureMessage(baseDir, workspaceDir);

        assertTrue("必须点名放错的文件，实际：" + message, message.contains("engine.yaml"));
        assertTrue("必须点名那个键，实际：" + message, message.contains("serverObserver"));
        assertTrue("必须指明该放到哪个文件，实际：" + message, message.contains("observer.yaml"));
    }

    private static EngineConfig loadConfig(Path baseDir, Path workspaceDir) throws Throwable {
        System.setProperty(CONFIG_PATH_PROPERTY, baseDir.toString());
        // WORKSPACE_CONFIG_PATH 是"文件路径"，其父目录才是工作区目录（与旧版语义一致）
        System.setProperty(WORKSPACE_PATH_PROPERTY, workspaceDir.resolve("workspace.yaml").toString());
        EngineConfig config = new EngineConfig();
        config.execute();
        return config;
    }

    /** 配置加载必须失败，返回异常消息（手写 try/catch：本模块 junit 钉在 4.12，没有 assertThrows）。 */
    private static String startupFailureMessage(Path baseDir, Path workspaceDir) throws Throwable {
        try {
            loadConfig(baseDir, workspaceDir);
        } catch (IllegalStateException expected) {
            return expected.getMessage();
        }
        throw new AssertionError("放错文件的配置必须让启动失败，但 EngineConfig.execute() 正常返回了");
    }

    private static void write(Path file, String content) throws Exception {
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
    }

    private static int countEngineConfigFields() {
        int count = 0;
        for (Field field : EngineConfigYaml.class.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) && !field.isSynthetic()) {
                count++;
            }
        }
        return count;
    }

    /** 从 {@code user.dir} 往上找 {@code src/main/resources/config}（surefire 的工作目录是模块目录）。 */
    private static Path findConfigResourceDir() {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            Path candidate = dir.resolve("src").resolve("main").resolve("resources").resolve("config");
            if (Files.isDirectory(candidate) && Files.isRegularFile(candidate.resolve("engine.yaml"))) {
                return candidate;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到 src/main/resources/config，起点："
                + System.getProperty("user.dir"));
    }
}
