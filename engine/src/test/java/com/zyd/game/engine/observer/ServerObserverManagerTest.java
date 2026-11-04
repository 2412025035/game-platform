package com.zyd.game.engine.observer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.observer.ServerObserver;
import com.zyd.game.engine.config.SystemPropertyKeys;

/**
 * 守住合并后的单一扩展点：{@link ServerObserver} 的四个钩子各自在哪个时点被调用、
 * 谁注册谁被调、以及"成对"这条保证。
 *
 * <p>
 * <b>为什么不走 {@code GameServerEngine.start()} 做正例</b>：{@code start()} 会真绑端口
 * （{@code TransportManager}）、启动<b>进程级且不可逆</b>的 actor runtime
 * （{@code SessionRequestLaneCommand}，见 {@code SessionRequestLaneTest} 的说明）、
 * 并加载 protobuf 描述符。这些副作用会污染同一个 JVM 里的其它用例。
 * 所以链内/链外两组钩子分别直接调用管理器的方法来验证，
 * <b>唯一</b>走门面 {@code start()} 的是最后一条 —— 它让链在 {@code CONFIG} 阶段就失败，
 * 因此跑不到端口与 actor。
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；{@code LOG} 是静态的，靠 {@link #resetLog()} 清空。
 */
public class ServerObserverManagerTest {

    /** 四个钩子的调用流水，元素形如 {@code <名字>:<钩子>}。 */
    private static final List<String> LOG = new ArrayList<String>();

    private String originalConfigPath;

    @Before
    public void resetLog() {
        LOG.clear();
        originalConfigPath = System.getProperty(SystemPropertyKeys.CONFIG_PATH);
    }

    @After
    public void restoreConfigPath() {
        if (originalConfigPath == null) {
            System.clearProperty(SystemPropertyKeys.CONFIG_PATH);
        } else {
            System.setProperty(SystemPropertyKeys.CONFIG_PATH, originalConfigPath);
        }
        LOG.clear();
    }

    /**
     * 正例：配置里那个观察者与代码注册的观察者都会被通知；
     * 配置创建的那个排在最后（它在 {@code _executeOnce()} 里才被创建）；
     * 链外的两个钩子按"与初始化相反"的顺序调用。
     */
    @Test
    public void fourHooksCoverBothTimingsAndTheConfiguredObserverIsRegisteredLast() throws Throwable {
        Path configDir = writeObserverYaml("serverObserver:\n"
                + "  className: \"com.zyd.game.engine.observer.ServerObserverManagerTest$ConfiguredObserver\"\n");
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, configDir.toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();

        ServerObserverManager manager = new ServerObserverManager(engine);
        manager.addObserver(new RecordingObserver("code"));

        manager.beforeServerStart();
        manager.execute();
        manager.afterServerStop();
        manager.rollback();

        assertEquals(Arrays.asList(
                "code:beforeServerStart",
                "code:onServerInit",
                "configured:onServerInit",
                "configured:afterServerStop",
                "code:afterServerStop",
                "configured:onServerDestroy",
                "code:onServerDestroy"),
                LOG);
        assertEquals("登记了两个观察者（代码注册 1 + 配置创建 1）", 2, manager.observersSnapshot().size());
    }

    /**
     * 未配置 {@code serverObserver.className} 时：不登记任何观察者，<b>也不抛异常</b>。
     * <p>
     * 这条守住的是"删掉 {@code DefaultServerObserver} 之后仍然安全"：
     * 过去这里会 new 一个空实现，现在返回 {@code null}（若写成 {@code Class.forName(null)}
     * 会 NPE，表现为"服务器静默起不来"）。
     */
    @Test
    public void unconfiguredObserverIsNotRegisteredAndDoesNotFailStartup() throws Throwable {
        Path configDir = writeEngineYaml("tcpServerPort: 61234\n");
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, configDir.toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();

        ServerObserverManager manager = new ServerObserverManager(engine);
        manager.addObserver(new RecordingObserver("code"));

        manager.beforeServerStart();
        manager.execute();
        manager.afterServerStop();
        manager.rollback();

        assertEquals("没配就是没登记，代码注册的那个照常", 1, manager.observersSnapshot().size());
        assertEquals(Arrays.asList(
                "code:beforeServerStart",
                "code:onServerInit",
                "code:afterServerStop",
                "code:onServerDestroy"),
                LOG);
    }

    /**
     * 链内那对钩子按<b>观察者粒度</b>配对：只有 {@code onServerInit} 成功返回过的观察者
     * 才会收到 {@code onServerDestroy}，且顺序与初始化相反。
     * <p>
     * 场景：第 2 个观察者的 {@code onServerInit} 抛异常 → 第 3 个的 init 不该被执行，
     * 回滚时只有第 1 个收到 destroy。
     */
    @Test
    public void onlyObserversWhoseInitReturnedReceiveOnServerDestroy() throws Throwable {
        Path configDir = writeEngineYaml("tcpServerPort: 61234\n");
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, configDir.toString());

        GameServerEngine engine = new GameServerEngine();
        engine.getConfig().execute();

        ServerObserverManager manager = new ServerObserverManager(engine);
        manager.addObserver(new RecordingObserver("first"));
        manager.addObserver(new ThrowingObserver("second"));
        manager.addObserver(new RecordingObserver("third"));

        try {
            manager.execute();
            fail("第 2 个观察者的 onServerInit 抛异常，execute 必须把异常抛出来（观察者初始化失败 = 启动失败）");
        } catch (IllegalStateException expected) {
            assertEquals("second:onServerInit", expected.getMessage());
        }
        manager.rollback();

        assertEquals(Arrays.asList(
                "first:onServerInit",
                "second:onServerInit",
                "first:onServerDestroy"),
                LOG);
    }

    /**
     * 成对保证（合并两个扩展点时修掉的老问题）：{@code beforeServerStart} 一定会配一个
     * {@code afterServerStop} —— 包括"启动失败"这条路径。
     * <p>
     * 做法：把配置指向一份<b>语法错误</b>的 engine.yaml，让链在 {@code CONFIG} 阶段就失败
     * （早于 {@code OBSERVER}、{@code REQUEST_LANE}、{@code TRANSPORT}），
     * 于是不会绑端口、不会启动 actor runtime。
     * <p>
     * 敏感性验证：删掉 {@code GameServerEngine.start()} catch 块里那行
     * {@code afterServerStop()} → 本用例失败（流水里只剩 {@code beforeServerStart}）。
     */
    @Test
    public void facadePairsBeforeServerStartWithAfterServerStopWhenStartFails() throws Throwable {
        Path configDir = writeEngineYaml("tcpServerPort: [未闭合的流式序列\n");
        System.setProperty(SystemPropertyKeys.CONFIG_PATH, configDir.toString());

        GameServerEngine engine = new GameServerEngine();
        engine.addServerObserver(new RecordingObserver("code"));

        engine.start();

        assertFalse("链在 CONFIG 阶段失败，服务器不应处于运行态", engine.isRunning());
        assertEquals(Arrays.asList(
                "code:beforeServerStart",
                "code:afterServerStop"),
                LOG);
    }

    /** 在临时目录里写一份 engine.yaml，返回该目录。 */
    private static Path writeEngineYaml(String content) throws Exception {
        return writeYaml("engine.yaml", content);
    }

    /**
     * 把内容写进 {@code observer.yaml}。
     * <p>
     * {@code serverObserver} 归 {@code observer.yaml}（见 {@code EngineConfigFile}）；
     * 2026-10-26 起"放错文件"是启动失败，所以这条用例不能再把它写进 engine.yaml。
     */
    private static Path writeObserverYaml(String content) throws Exception {
        return writeYaml("observer.yaml", content);
    }

    private static Path writeYaml(String fileName, String content) throws Exception {
        Path dir = Files.createTempDirectory("engine-observer-test");
        Files.write(dir.resolve(fileName), content.getBytes(StandardCharsets.UTF_8));
        return dir;
    }

    /** 把四个钩子都记进 {@link #LOG} 的观察者。 */
    private static class RecordingObserver extends ServerObserver {

        private final String name;

        RecordingObserver(String name) {
            this.name = name;
        }

        @Override
        public void beforeServerStart() {
            LOG.add(name + ":beforeServerStart");
        }

        @Override
        public void onServerInit() {
            LOG.add(name + ":onServerInit");
        }

        @Override
        public void onServerDestroy() {
            LOG.add(name + ":onServerDestroy");
        }

        @Override
        public void afterServerStop() {
            LOG.add(name + ":afterServerStop");
        }
    }

    /** {@code onServerInit} 抛异常的观察者。 */
    private static class ThrowingObserver extends ServerObserver {

        private final String name;

        ThrowingObserver(String name) {
            this.name = name;
        }

        @Override
        public void onServerInit() {
            LOG.add(name + ":onServerInit");
            throw new IllegalStateException(name + ":onServerInit");
        }
    }

    /**
     * 由 {@code serverObserver.className} 反射创建的观察者。
     * <p>
     * 必须是 {@code public static} 且有无参构造：{@code ServerObserverManager} 走的是
     * {@code getDeclaredConstructor()} + {@code setAccessible(true)}，
     * 但类本身要能被 {@code Class.forName} 从配置里点名。
     */
    public static class ConfiguredObserver extends ServerObserver {

        public ConfiguredObserver() {
        }

        @Override
        public void onServerInit() {
            LOG.add("configured:onServerInit");
        }

        @Override
        public void onServerDestroy() {
            LOG.add("configured:onServerDestroy");
        }

        @Override
        public void afterServerStop() {
            LOG.add("configured:afterServerStop");
        }
    }
}
