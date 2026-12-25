package com.zyd.game.jdbc.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.logging.Logger;

import org.junit.Test;

import com.zaxxer.hikari.HikariConfig;

/**
 * {@link HikariPools} 的驱动三态守卫：<b>空 → 不指定、加载不到 → 不指定、能加载 → 指定</b>。
 *
 * <h2>为什么值得测</h2>
 * 这三条就是「换驱动只换 jar、不改数据库」的全部判据，而且它们的失效方式很安静：
 * 一旦在「加载不到」的分支里改成无条件 {@code setDriverClassName}，症状是连库时抛
 * {@code Failed to load driver class ...}，看起来像驱动没装、网络不通或配置写错，
 * 很难归因到装配代码。本用例直接看 {@link HikariConfig#getDriverClassName()}，
 * 把判据钉在「配置对象上到底有没有那个值」。
 *
 * <p>另外两条守的是宽容的<b>边界</b>：{@link HikariPools#checkUrlServable} 必须在
 * 「没有驱动认领该 URL 前缀」时当场失败 —— 否则宽容会退化成「池建成功、每次取连接都失败」。
 *
 * <h2>为什么不连真库</h2>
 * 连真库的那条在 {@code mainserver} 的 {@code DbManagerTest} / {@code JdbcDbTest}（需要
 * {@code -Dplatform.resource.db.properties}，缺省跳过）。本用例只测「配置决策」，不需要任何驱动，
 * 所以它在本模块的普通构建里一定跑得到 —— 判据不能只存在于需要外部环境的用例里。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link HikariPools#applyDriverIfUsable} 的 {@code catch} 分支改成
 * {@code config.setDriverClassName(trimmed)} → {@link #unloadableDriverIsNotApplied()} 红；
 * 删掉开头的空值判断 → {@link #blankDriverIsNotApplied()} 红；
 * 把 {@link HikariPools#create} 里那行 {@code checkUrlServable} 删掉 →
 * {@link #unservableUrlFailsAtPoolCreationTime()} 仍绿（它直接调判定方法），
 * 所以那条的敏感性要这样验：把 {@code checkUrlServable} 的 catch 分支改成
 * {@code return;} → 该用例红（它断言必须抛）。
 */
public class HikariPoolsTest {

    private static final String ABSENT_DRIVER = "com.example.absent.jdbc.Driver";

    /**
     * 一个肯定能在 classpath 上加载到的驱动类名。HikariCP 7 的 setDriverClassName 会实例化并校验
     * {@link java.sql.Driver}，所以不能用任意类（如 java.lang.String）冒充，必须提供公开的测试驱动实现。
     */
    private static final String PRESENT_CLASS = FakeDriver.class.getName();

    @Test
    public void blankDriverIsNotApplied() {
        for (String driver : new String[] {null, "", "   "}) {
            HikariConfig config = new HikariConfig();
            HikariPools.applyDriverIfUsable(config, driver, "jdbc:mysql://h/db");
            assertNull("空 / 空白 / null 驱动必须留给 JDBC 4 自动发现（外部实现在 null 上直接 NPE）",
                    config.getDriverClassName());
        }
    }

    @Test
    public void unloadableDriverIsNotApplied() {
        HikariConfig config = new HikariConfig();
        HikariPools.applyDriverIfUsable(config, ABSENT_DRIVER, "jdbc:mysql://h/db");
        assertNull("加载不到的驱动不得写进配置，否则 Hikari 会在建池时抛 Failed to load driver class",
                config.getDriverClassName());
    }

    @Test
    public void loadableDriverIsApplied() {
        HikariConfig config = new HikariConfig();
        HikariPools.applyDriverIfUsable(config, "  " + PRESENT_CLASS + "  ", "jdbc:mysql://h/db");
        assertEquals("能加载的驱动要照旧指定（同一 classpath 上有多个驱动时靠它来选），且去掉首尾空白",
                PRESENT_CLASS, config.getDriverClassName());
    }

    @Test
    public void loadableNonDriverClassIsNotApplied() {
        HikariConfig config = new HikariConfig();
        HikariPools.applyDriverIfUsable(config, "java.lang.String", "jdbc:mysql://h/db");
        assertNull("能加载但不是 java.sql.Driver 实现的类不能被指定为驱动"
                        + "（HikariCP 7 setDriverClassName 会实例化并校验，失败后按 URL 自动发现）",
                config.getDriverClassName());
    }

    @Test
    public void extraPropertiesAreApplied() {
        HikariConfig config = new HikariConfig();
        Map<String, String> props = new HashMap<String, String>();
        props.put("maximumPoolSize", "7");
        props.put("poolName", "configured-name");

        HikariPools.populateExtraProperties(config, props);

        assertEquals("配置表里的池参数必须真的生效（不生效时表现为「配了 200 却按默认 10 跑」）",
                7, config.getMaximumPoolSize());
        assertEquals("poolName 由配置决定", "configured-name", config.getPoolName());
    }

    @Test
    public void unknownExtraPropertyIsRejected() {
        Map<String, String> props = new HashMap<String, String>();
        props.put("notAHikariProperty", "1");

        // 建池层没有任何白名单：不是 Hikari 属性名的键一律失败
        try {
            HikariPools.populateExtraProperties(new HikariConfig(), props);
            fail("非 Hikari 属性必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(String.valueOf(expected.getMessage()).contains("notAHikariProperty"));
        }
    }

    /**
     * 资源库 {@code connPool} 段里的两个非池参数键，传到建池层时必须按拼写错误处理。
     *
     * <p>{@code connPoolClassName}（连哪个连接池实现的记录）与 {@code connPoolProperties}
     * （去哪一段取池属性的指示）由 {@code ResourceDbConfigLoader} 在读配置时取走。
     * 这里若放行它们，等于建池层认识某一张配置表的键名；一旦加载器漏取，错误会被吞掉。
     */
    @Test
    public void resourceConfDirectiveKeysAreRejected() {
        for (String key : new String[] {"connPoolProperties", "connPoolClassName"}) {
            Map<String, String> props = new HashMap<String, String>();
            props.put(key, "connPool");
            try {
                HikariPools.populateExtraProperties(new HikariConfig(), props);
                fail("非池参数的键必须由读配置的那一层取走，不能传到建池层：" + key);
            } catch (IllegalStateException expected) {
                assertTrue("要点名是哪个键：" + expected.getMessage(),
                        String.valueOf(expected.getMessage()).contains(key));
            }
        }
    }

    /**
     * 拼错的池参数必须失败，不能静默按默认值跑。
     *
     * <p>{@code maxPoolSize} 是 {@code maximumPoolSize} 的常见误写。没有对应 setter 的键会被静默跳过，
     * 症状是「配了 200 却只有 10 条连接」—— 只在压测/生产高峰暴露，且不会让人怀疑到拼写。
     */
    @Test
    public void misspelledExtraPropertyFails() {
        Map<String, String> props = new HashMap<String, String>();
        props.put("maxPoolSize", "200");
        try {
            HikariPools.populateExtraProperties(new HikariConfig(), props);
            fail("没有对应 Hikari 配置项的属性必须抛，而不是静默忽略");
        } catch (IllegalStateException expected) {
            String message = String.valueOf(expected.getMessage());
            assertTrue("要点名是哪个键：" + message, message.contains("maxPoolSize"));
            assertTrue("要给出正确属性名作为线索：" + message, message.contains("maximumPoolSize")
                    || message.contains("Hikari 的属性名"));
        }
    }

    @Test
    public void nullExtraPropertiesAreSafe() {
        HikariPools.populateExtraProperties(new HikariConfig(), null);
    }

    @Test
    public void shortNameDropsSchemeAndQuery() {
        assertEquals("h:3306/db", HikariPools.shortName("jdbc:mysql://h:3306/db?useSSL=false"));
        assertEquals("h:3306/db", HikariPools.shortName("jdbc:mysql://h:3306/db"));
        assertEquals("unknown", HikariPools.shortName(null));
    }

    /**
     * 没人认领的 URL 必须<b>当场</b>失败。
     *
     * <p>判据来自一条真实的降级路径：外部 {@code dbconnector} 打开 JDBC 监控后把驱动换成
     * {@code com.p6spy.engine.spy.P6SpyDriver}、URL 换成 {@code jdbc:p6spy:mysql://...}。
     * P6Spy 不在 classpath 时，宽容的「不指定驱动」救不回来 —— 池会建成功，然后每次取连接都
     * {@code No suitable driver}。那种症状（启动正常、业务全挂）比建池期失败难查得多。
     */
    @Test
    public void unservableUrlFailsAtPoolCreationTime() {
        try {
            HikariPools.checkUrlServable("jdbc:p6spy:mysql://h:3306/db", "com.p6spy.engine.spy.P6SpyDriver");
            fail("没有任何驱动接受 jdbc:p6spy: 前缀时必须当场抛，而不是留到第一次取连接");
        } catch (IllegalStateException expected) {
            String message = String.valueOf(expected.getMessage());
            assertTrue("错误信息要能直接指向动作：带 URL", message.contains("jdbc:p6spy:mysql://h:3306/db"));
            assertTrue("错误信息要带配置里的驱动名", message.contains("com.p6spy.engine.spy.P6SpyDriver"));
            assertTrue("错误信息要给出修法", message.contains("permitMysqlScheme"));
        }
    }

    /**
     * 有驱动认领时不得抛：用本用例自己注册的假驱动，避免依赖任何真实驱动 jar。
     *
     * <p><b>为什么用假驱动</b>：{@code jdbc-pool} 刻意不依赖任何 JDBC 驱动（驱动由消费方决定），
     * 所以这里必须自己造一个能接受 {@code jdbc:fake:} 前缀的驱动，判据才在任何机器上都成立。
     */
    @Test
    public void servableUrlPasses() throws Exception {
        Driver fake = new FakeDriver();
        DriverManager.registerDriver(fake);
        try {
            HikariPools.checkUrlServable("jdbc:fake:anything", null);
        } finally {
            DriverManager.deregisterDriver(fake);
        }
    }

    /** 测试用驱动替身：公开类 + 公开无参构造，满足 HikariCP 7 的实例化与类型校验。 */
    public static class FakeDriver implements Driver {
        @Override
        public Connection connect(String url, Properties info) {
            return null;
        }

        @Override
        public boolean acceptsURL(String url) {
            return url != null && url.startsWith("jdbc:fake:");
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getGlobal();
        }
    }
}
