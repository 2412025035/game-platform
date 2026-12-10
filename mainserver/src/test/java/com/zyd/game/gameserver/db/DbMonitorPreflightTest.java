package com.zyd.game.gameserver.db;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * {@link DbMonitorPreflight} 的两条分支：<b>关着就放行、开着但没能力就响亮失败</b>。
 *
 * <h2>为什么这条必须有</h2>
 * {@code enableJdbcMonitor} 打开的是<b>开发期</b>的 SQL 排查（p6spy 打印真正执行的 SQL 与耗时），
 * 不是运行期能力。配置开着而 jar 不在 classpath 时，外部实现会在<b>建池期</b>抛
 * 「没有任何驱动能处理这个 URL」—— 报错里既没有库组名、也没有 {@code enableJdbcMonitor} 这个词，
 * 排查会被引到「驱动配错了」。这条用例要求异常消息<b>指名库组与库</b>，并说清「这是开发期工具」。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code require(...)} 里的 {@code if} 去掉（即永不抛）→
 * {@link #enabledWithoutDriverFailsAndNamesGroupAndDatabase()} 红；
 * 把消息里的库组名删掉 → 同一组断言红。
 */
public class DbMonitorPreflightTest {

    @Test
    public void disabledIsAlwaysAllowed() {
        // 关着的时候与 classpath 无关：两种情况都必须放行
        DbMonitorPreflight.require("user", "userdb1", false, false);
        DbMonitorPreflight.require("user", "userdb1", false, true);
    }

    @Test
    public void enabledWithDriverPresentIsAllowed() {
        DbMonitorPreflight.require("user", "userdb1", true, true);
    }

    @Test
    public void enabledWithoutDriverFailsAndNamesGroupAndDatabase() {
        try {
            DbMonitorPreflight.require("user", "userdb1", true, false);
            fail("要求开启 JdbcMonitor 但 p6spy 不在 classpath 时必须抛，不能静默忽略");
        } catch (IllegalStateException expected) {
            String message = expected.getMessage();
            assertTrue("要指名库组：" + message, message.contains("user"));
            assertTrue("要指名库：" + message, message.contains("userdb1"));
            assertTrue("要点出缺的是哪个类：" + message, message.contains("com.p6spy.engine.spy.P6SpyDriver"));
            assertTrue("要说明是哪条配置：" + message, message.contains("enableJdbcMonitor"));
            assertTrue("要给两条修法（改配置 / 加回依赖）：" + message,
                    message.contains("①") && message.contains("②"));
            assertTrue("要说明为什么不能静默忽略：" + message, message.contains("以为在打 SQL"));
        }
    }

    @Test
    public void driverDetectionDoesNotThrow() {
        // 本工程 classpath 上没有 p6spy（2026-11-18 退出），但探测本身不能抛
        DbMonitorPreflight.isMonitorDriverPresent();
    }
}
