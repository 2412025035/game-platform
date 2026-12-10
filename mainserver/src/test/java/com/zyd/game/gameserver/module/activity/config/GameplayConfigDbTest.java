package com.zyd.game.gameserver.module.activity.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.file.Path;
import java.util.Properties;

import org.junit.Test;

/**
 * {@link GameplayConfigDb} 的配置契约：<b>键名 / 必填 / 一次报全部问题</b>。
 *
 * <p><b>为什么要有这条用例</b>：这个配置文件是「配了就必须生效」的那一类 ——
 * 键名写错时若静默当成「没配」，运维会以为玩法配置在热更，实际从来没读过。
 * 所以键名拼错、缺键都必须<b>在启动期抛</b>，且消息里指名是哪个键。
 */
public class GameplayConfigDbTest {

    private static final Path SOURCE = Path.of("gameplay-config-db.properties");

    @Test
    public void shouldParseTheThreeRequiredKeys() {
        GameplayConfigDb db = GameplayConfigDb.parse(properties(
                "url", "jdbc:mariadb://127.0.0.1:3306/platform_config",
                "user", "reader",
                "password", "s3cret"), SOURCE);

        assertTrue("url 原样保留", db.url().contains("platform_config"));
        assertEquals("reader", db.user());
        assertEquals("s3cret", db.password());
        assertTrue("口令不能出现在 toString 里（配置对象经常被顺手打进日志）",
                !db.toString().contains("s3cret"));
        assertTrue("toString 必须闭合右括号：" + db, db.toString().endsWith("]"));
        assertEquals("不写 driver 就不显式加载", "", db.driver());
    }

    @Test
    public void shouldAcceptAnExplicitEmptyPassword() {
        GameplayConfigDb db = GameplayConfigDb.parse(properties(
                "url", "jdbc:mariadb://127.0.0.1:3306/platform_config",
                "user", "root",
                "password", ""), SOURCE);
        assertEquals("空口令要能显式表达（否则本地实例永远配不上）", "", db.password());
    }

    @Test
    public void shouldRejectAnUnknownKeyByName() {
        try {
            GameplayConfigDb.parse(properties(
                    "url", "jdbc:mariadb://127.0.0.1:3306/platform_config",
                    "user", "root",
                    "password", "",
                    "dbname", "platform_config"), SOURCE);
            fail("键名拼错必须抛：静默忽略会让人以为配上了");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息里要指名那个键：" + expected.getMessage(), expected.getMessage().contains("dbname"));
        }
    }

    @Test
    public void shouldReportAllMissingKeysAtOnce() {
        try {
            GameplayConfigDb.parse(properties("driver", "org.mariadb.jdbc.Driver"), SOURCE);
            fail("缺必填键必须抛");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            assertTrue("要一次报出全部问题，而不是改一个重启一次：" + message,
                    message.contains("url") && message.contains("user") && message.contains("password"));
        }
    }

    @Test
    public void driverIsOptionalAndKnown() {
        // driver 是可选键；写了就必须真正保留并在 dataSource() 时显式 Class.forName。
        GameplayConfigDb db = GameplayConfigDb.parse(properties(
                "url", "jdbc:mariadb://127.0.0.1:3306/platform_config",
                "user", "root",
                "password", "",
                "driver", "org.mariadb.jdbc.Driver"), SOURCE);
        assertEquals("root", db.user());
        assertEquals("org.mariadb.jdbc.Driver", db.driver());
        assertTrue("存在的驱动应正常构造 DataSource", db.dataSource() != null);
    }

    @Test
    public void driverIsLoadedExplicitlyAndFailureNamesTheClass() {
        // DriverManagerDataSource 自己不加载驱动，配置了不存在的驱动必须在 dataSource() 时显式抛并指名类名。
        GameplayConfigDb db = GameplayConfigDb.parse(properties(
                "url", "jdbc:mysql://127.0.0.1:3306/platform_config",
                "user", "root",
                "password", "",
                "driver", "com.example.NoSuchGameplayDriver"), SOURCE);
        try {
            db.dataSource();
            fail("驱动类不在 classpath 时必须抛，并在消息里指名类名");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("com.example.NoSuchGameplayDriver"));
        }
    }

    private static Properties properties(String... keyValues) {
        Properties properties = new Properties();
        for (int index = 0; index < keyValues.length; index += 2) {
            properties.setProperty(keyValues[index], keyValues[index + 1]);
        }
        return properties;
    }
}
