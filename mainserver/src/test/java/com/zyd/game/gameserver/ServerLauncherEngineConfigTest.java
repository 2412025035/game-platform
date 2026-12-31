package com.zyd.game.gameserver;

import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.util.YamlHelper;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/**
 * {@link ServerLauncher} 选自有引擎时的<b>配置前置检查</b>（纯逻辑，不起引擎）。
 *
 * <h2>为什么这条值得单独测</h2>
 * 缺 {@code engine.yaml} 时引擎不会当场报错，而是继续用默认值跑，
 * 随后可能在 proto、处理器或其它配置处以离根因很远的异常失败。
 * 前置检查直接指出：<b>这台机器没有自有引擎那 5 个 yaml</b>。
 *
 * <p>2026-12-03 起默认配置在模块自己的 {@code src/main/resources/mainserver-config/}，
 * 所以这里同时守着「classpath 默认值能找到」与「显式 -D 仍然优先」两条。
 *
 * <p>入口收敛为单一引擎之后，原来<b>不带任何参数也能起</b>的部署会走这条路，
 * 所以这条失败信息必须同时给出：缺的是哪个文件、清单在哪、怎么回滚。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ServerLauncher#missingEngineYamlMessage()} 里的 {@code engineYamlExists} 判断去掉
 * （永远返回说明）→ {@link #presentEngineYamlPassesTheCheck()} 红；把返回值改成 {@code null}
 * （不做检查）→ {@link #missingEngineYamlNamesThePathAndTheRollback()} 红。
 * <p><b>用例必须还原系统属性</b>：{@code com.zyd.game.engine.configPath} 是进程级的，
 * 改完不还原会让后面任何读到它的用例（包括真实进程探针）行为变化。
 */
public class ServerLauncherEngineConfigTest {

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private String originalConfigPath;

    @Before
    public void saveSystemProperty() {
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
    }

    @After
    public void restoreSystemProperty() {
        if (originalConfigPath == null) {
            System.clearProperty(SystemPropertyKeys.CONFIG_PATH);
        } else {
            System.setProperty(SystemPropertyKeys.CONFIG_PATH, originalConfigPath);
        }
    }

    @Test
    public void missingEngineYamlNamesThePathAndTheRollback() throws Exception {
        File dir = folder.newFolder("own-engine-config");
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, dir.getAbsolutePath());

        String message = ServerLauncher.missingEngineYamlMessage();

        assertNotNull("缺 engine.yaml 必须给出一条说明，不能静默继续", message);
        assertTrue("要打出实际找的路径，否则不知道它读的是哪个目录：" + message,
                message.contains(new File(dir, "engine.yaml").getAbsolutePath()));
        assertTrue("要给回滚方式 —— 缺省是自有引擎之后，这是最需要的一句话：" + message,
                message.contains("回滚") && message.contains("部署件"));
        assertTrue("要指名清单，别让人从「端口」相关报错倒推：" + message,
                message.contains("own-engine-deployment.md"));
        assertTrue("要说清自有引擎需要几个 yaml，否则不知道还缺什么：" + message,
                message.contains("5 个 yaml"));
    }

    @Test
    public void presentEngineYamlPassesTheCheck() throws Exception {
        File dir = folder.newFolder("own-engine-ready");
        assertTrue(new File(dir, "engine.yaml").createNewFile());
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, dir.getAbsolutePath());

        assertNull("配置齐了就不能再拦：这条检查只管「文件不在」，不管内容对不对",
                ServerLauncher.missingEngineYamlMessage());
    }

    @Test
    public void configuredDirectoryWinsOverTheDefault() throws Exception {
        File dir = folder.newFolder("explicit-config");
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, dir.getAbsolutePath());

        assertEquals("显式 -D 必须优先生效（否则部署方的目录被忽略、去读模块自带配置）",
                dir.getAbsolutePath(), ServerLauncher.engineConfigLocation());
    }

    @Test
    public void blankOrMissingPropertyFallsBackToTheBundledConfig() {
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, "   ");
        String fromBlank = ServerLauncher.engineConfigLocation();
        System.clearProperty(SystemPropertyKeys.CONFIG_PATH);
        String fromMissing = ServerLauncher.engineConfigLocation();

        assertEquals("空白与未设要等价（部署脚本常把未定义的变量传成空串）", fromBlank, fromMissing);
        assertEquals("默认值必须指向模块自己的 resources，零参数启动才读得到",
                ServerLauncher.BUNDLED_CONFIG_DIR, fromBlank);
    }

    @Test
    public void bundledEngineYamlIsFoundOnClasspath() {
        System.clearProperty(SystemPropertyKeys.CONFIG_PATH);

        assertNull("模块 resources 里已经有 engine.yaml，零参数启动不该再拦",
                ServerLauncher.missingEngineYamlMessage());
    }

    @Test
    public void missingClasspathEngineYamlNamesTheResource() {
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, "classpath:no-such-dir/");

        String message = ServerLauncher.missingEngineYamlMessage();

        assertNotNull("classpath 上没有 engine.yaml 时必须给出说明", message);
        assertTrue("要打出实际找的资源名：" + message,
                message.contains("classpath:no-such-dir/engine.yaml"));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void bundledExtensionOrderKeepsItemBeforePlacementBeforePeer() {
        Map<String, Object> root = YamlHelper.loadYamlMap(
                "classpath:mainserver-config/extension.yaml");
        assertNotNull("随包 extension.yaml 必须存在", root);
        Map<String, Object> factory = (Map<String, Object>) root.get("extensionFactory");
        List<Map<String, Object>> extensions = (List<Map<String, Object>>) factory.get("extensions");

        List<String> classNames = extensions.stream()
                .map(item -> (String) item.get("className")).toList();
        // 列表顺序 = init 顺序（destroy 严格逆序）。这里只断言 extension.yaml 注释里的真实依赖，
        // 新增无关玩法扩展无需改测试；调整有约束的顺序必须显式说明理由并同步注释。
        assertOrder(classNames, "ItemStoreExtension", "MailboxExtension",
                "Mailbox 启动期要读 UserItemRuntime");
        assertOrder(classNames, "ItemStoreExtension", "PlacementExtension",
                "Placement 的 drain 刷库要用 FlushRuntime");
        assertOrder(classNames, "ItemStoreExtension", "PeerExtension",
                "Peer 启动期要读 UserItemRuntime");
        assertOrder(classNames, "ItemStoreExtension", "RiskSignalExtension",
                "风控信号共用 DbManager 连接池，destroy 逆序先停采集");
        assertOrder(classNames, "PlacementExtension", "PeerExtension",
                "Peer 构造按用户投递路由时读 PlacementRuntime.current()");
        assertOrder(classNames, "RoomExtension", "PeerExtension",
                "Room 要登记跨服房间下行操作，Peer 启动时会冻结操作表");
        assertOrder(classNames, "RoomExtension", "MatchExtension",
                "Match 按 RoomRuntime 查房型");
        assertOrder(classNames, "MatchExtension", "PeerExtension",
                "Match 登记 match.found 入站操作，必须在操作表冻结前");
        assertOrder(classNames, "RoomExtension", "DoudizhuExtension",
                "Doudizhu 要往 RoomManager 注册房型与插件");

        for (String className : classNames) {
            Class<?> type;
            try {
                type = Class.forName(className);
            } catch (ClassNotFoundException e) {
                fail("扩展类不存在：" + className);
                return;
            }
            assertTrue(className + " 必须是 Extension", Extension.class.isAssignableFrom(type));
            try {
                assertNotNull(className + " 缺少引擎反射要求的 (int) 构造",
                        type.getDeclaredConstructor(int.class));
            } catch (NoSuchMethodException e) {
                fail(className + " 缺少引擎反射要求的 (int) 构造");
            }
        }
    }

    private static void assertOrder(List<String> ordered, String before, String after, String reason) {
        int beforeIdx = indexOfSimpleName(ordered, before);
        int afterIdx = indexOfSimpleName(ordered, after);
        assertTrue("init 顺序约束被破坏：" + before + " 必须在 " + after + " 之前（" + reason + "）",
                beforeIdx >= 0 && afterIdx >= 0 && beforeIdx < afterIdx);
    }

    private static int indexOfSimpleName(List<String> classNames, String simpleName) {
        String suffix = "." + simpleName;
        for (int i = 0; i < classNames.size(); i++) {
            if (classNames.get(i).endsWith(suffix)) {
                return i;
            }
        }
        return -1;
    }

    @Test
    public void relativeProtoPathResolvesToRepoRoot() {
        String resolved = ServerLauncher.resolveRepoRelative("game-platform/proto");

        assertTrue("相对 proto 路径必须解析成存在的目录，实际：" + resolved,
                Files.isDirectory(Paths.get(resolved)));
        assertTrue("解析结果应落在仓库根的 game-platform/proto，实际：" + resolved,
                resolved.replace('\\', '/').endsWith("game-platform/proto"));
    }

    @Test
    public void engineWorkspaceDefaultPointsAtAnExistingDirectory() {
        // 引擎把 workspace.yaml 的父目录当工作区目录写 port.txt/pid.txt；
        // 这里验证 ServerLauncher 给出的默认位置是可用的真实目录，且占位文件本身不存在。
        String original = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        System.clearProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
        try {
            ServerLauncher.applyEngineWorkspaceDefault();
            String path = System.getProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);

            assertNotNull("缺省时必须补一个工作区路径，否则 port.txt 写到 ./config/ 失败", path);
            assertTrue("工作区目录（workspace.yaml 的父目录）必须真实存在，实际：" + path,
                    Files.isDirectory(Paths.get(path).getParent()));
            assertFalse("workspace.yaml 本身不能存在，否则会被当成旧版单文件覆盖并启动失败",
                    Files.exists(Paths.get(path)));
        } finally {
            if (original == null) {
                System.clearProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH);
            } else {
                System.setProperty(SystemPropertyKeys.WORKSPACE_CONFIG_PATH, original);
            }
        }
    }

    @Test
    public void semicolonSeparatedRelativePathsAreEachResolved() {
        // 引擎的 proto 路径支持 ';' 多目录；Paths.get("a;b") 会把整串当成一个路径，
        // 所以这里必须逐段解析（否则只有第一段生效，其余段被拼进同一个目录名）。
        String resolved = ServerLauncher.resolveRepoRelative(
                "game-platform/proto;game-platform/proto/com/zyd/game/gameserver/user");
        String[] parts = resolved.split(";");

        assertEquals("分号分隔的每一段都要各自解析", 2, parts.length);
        assertTrue("第一段应落在 game-platform/proto，实际：" + parts[0],
                parts[0].replace('\\', '/').endsWith("game-platform/proto"));
        assertTrue("第二段应落在 user 协议面，实际：" + parts[1],
                parts[1].replace('\\', '/').endsWith("game-platform/proto/com/zyd/game/gameserver/user"));
    }
}
