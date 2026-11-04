package com.zyd.game.engine;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Constructor;

import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.engine.config.EngineConfig;
import com.zyd.game.engine.extension.ExtensionManager;
import com.zyd.game.engine.api.extension.ExtensionObserver;
import com.zyd.game.engine.handler.admin.AdminMessageHandler;

/**
 * 守住"未配置任何可选段落时，组件仍能构造/初始化"—— 也就是引擎能不能被启动这件事。
 *
 * <p>
 * <b>为什么单独有这个用例类</b>：2026-10-12 做自有引擎基准时实测发现，引擎
 * <b>用任何配置都启动不了</b>，两个阻塞都是"未配置就 NPE"：
 * <ol>
 *   <li>{@code ExtensionManager}：{@code extensionFactory.observer} 没配 →
 *       {@code Class.forName(null)} → NPE（{@code EXTENSION} 阶段，整条链回滚）；</li>
 *   <li>{@code AdminMessageHandler} 构造器：{@code AdminAcccessibleIPRegex} 全仓无配置来源 →
 *       {@code Pattern.compile(null)} → NPE（{@code HANDLER} 阶段）。</li>
 * </ol>
 * 而<b>全仓此前没有任何地方 {@code new GameServerEngine()}</b>，
 * 所以 362 条用例全绿也照样漏掉了它们 —— 判据：<b>用例全绿 ≠ 引擎能启动</b>。
 * 本类把这条判据钉住：不启动整条链（那会绑端口并关掉进程级 actor runtime，污染同 JVM 的其它用例），
 * 只验证"未配置时这两个组件各自能过"。
 *
 * <p>
 * <b>敏感性验证（1:1，实测）</b>：把 {@code createExtensionObserverInstance} 的空值回退去掉 →
 * {@code extensionManagerSurvivesWithoutAnyExtensionConfig} 失败（NPE）；
 * 把 {@code AdminMessageHandler} 的构造改回 {@code Pattern.compile(getConfigValueByKey(...))} →
 * {@code adminHandlerSurvivesWithoutAdminConfig} 失败（NPE）。
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；引擎实例只在本类内使用，不启动命令链。
 */
public class UnconfiguredComponentsTest {

    /** 一个未执行任何配置加载的引擎（构造期不读配置，见 §八·6）。 */
    private static GameServerEngine engine;

    @BeforeClass
    public static void setUpEngine() throws Throwable {
        engine = new GameServerEngine();
        // 配置只有执行过 CONFIG 阶段才可用；这里显式跑一次（默认 ./config/ 不存在 → 全默认值）。
        EngineConfig config = engine.getConfig();
        config.execute();
        assertNotNull("配置执行后应可读（默认值兜底）", config.getHost());
    }

    /**
     * 未配置 {@code extensionFactory} 时，{@code ExtensionManager} 必须回退到默认空操作观察者。
     * <p>
     * 断言两件事：不抛异常、拿到的观察者确实是 {@code DefaultExtensionObserver}
     * （不是"随便给了个 null 然后别处在用的时候才炸"）。
     */
    @Test
    public void extensionManagerSurvivesWithoutAnyExtensionConfig() throws Throwable {
        ExtensionManager manager = new ExtensionManager(engine);
        try {
            manager.execute();
        } catch (NullPointerException e) {
            fail("未配置扩展观察者时不应 NPE（应回退 DefaultExtensionObserver）：" + e);
        }
        // 用反射读私有字段：不为测试在生产代码上加访问器（那会让"谁能读它"这件事变模糊）。
        java.lang.reflect.Field field = ExtensionManager.class.getDeclaredField("extensionObserver");
        field.setAccessible(true);
        ExtensionObserver observer = (ExtensionObserver) field.get(manager);
        assertNotNull("未配置时必须回退到默认空操作观察者，而不是 null", observer);
        assertTrue("回退的应当是 DefaultExtensionObserver，实际是 " + observer.getClass().getName(),
                observer.getClass().getName().endsWith("DefaultExtensionObserver"));
    }

    /**
     * 未配置 admin 三件套时，{@code AdminMessageHandler} 必须能构造出来（不 NPE）。
     * <p>
     * 处理器表由 {@code EMessageHandler} 枚举决定，ADMIN 一定会被构造 ——
     * 所以这里构造不出来就等于"引擎起不来"。
     */
    @Test
    public void adminHandlerSurvivesWithoutAdminConfig() throws Throwable {
        Constructor<AdminMessageHandler> constructor = AdminMessageHandler.class
                .getDeclaredConstructor(byte.class, boolean.class, GameServerEngine.class);
        constructor.setAccessible(true);
        try {
            AdminMessageHandler handler = constructor.newInstance((byte) 1, true, engine);
            assertNotNull(handler);
        } catch (NullPointerException e) {
            fail("未配置 admin 参数时不应 NPE（应禁用普通 admin 并打 WARN）：" + e);
        }
    }
}
