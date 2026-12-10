package com.zyd.game.gameserver.module.activity.config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.file.Path;
import java.util.Optional;
import java.util.Properties;

import org.junit.After;
import org.junit.Test;

/**
 * {@link GameParamDb} 的配置解析：<b>缺省不启用 / 配了就必须生效 / 一次报全部问题</b>。
 *
 * <p>这三条对应三种真实事故：不设属性却以为在生效；键名写错却静默退回「不启用」；
 * 一次只报一个问题，改一个键重启一次。
 */
public class GameParamDbTest {

    private final Path source = Path.of("params-db.properties");

    @After
    public void clearProperty() {
        System.clearProperty(GameParamDb.CONFIG_PATH_PROPERTY);
    }

    private static Properties valid() {
        Properties properties = new Properties();
        properties.setProperty(GameParamDb.KEY_URL, "jdbc:mysql://127.0.0.1:3306/platform_config");
        properties.setProperty(GameParamDb.KEY_USER, "app");
        properties.setProperty(GameParamDb.KEY_PASSWORD, "secret");
        properties.setProperty(GameParamDb.KEY_ENV, "prod");
        return properties;
    }

    @Test
    public void parsesValidProperties() {
        GameParamDb db = GameParamDb.parse(valid(), source);

        assertEquals("jdbc:mysql://127.0.0.1:3306/platform_config", db.url());
        assertEquals("app", db.user());
        assertEquals("secret", db.password());
        assertEquals("prod", db.env());
    }

    @Test
    public void toStringMasksPassword() {
        String text = GameParamDb.parse(valid(), source).toString();

        assertTrue("配置对象经常被顺手打进日志，口令必须打码：" + text, text.contains("password=***"));
        assertTrue("但口令原文不能出现：" + text, !text.contains("secret"));
    }

    @Test
    public void missingEnvIsReportedByName() {
        Properties properties = valid();
        properties.remove(GameParamDb.KEY_ENV);

        try {
            GameParamDb.parse(properties, source);
            fail("缺 env 必须启动期失败：不配环境只能靠猜，而猜错的表现是「读到另一个环境的值」");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要指名缺哪个键：" + expected.getMessage(),
                    expected.getMessage().contains(GameParamDb.KEY_ENV));
        }
    }

    @Test
    public void unknownKeyIsReported() {
        Properties properties = valid();
        properties.setProperty("evn", "prod");

        try {
            GameParamDb.parse(properties, source);
            fail("不认识的键必须报错：拼错的键会被静默忽略，而现象是「配了没生效」");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("evn"));
        }
    }

    @Test
    public void allProblemsAreReportedAtOnce() {
        Properties properties = new Properties();
        properties.setProperty("evn", "prod");

        try {
            GameParamDb.parse(properties, source);
            fail("缺 4 个必填键必须一次报出来");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            assertTrue("url 要报：" + message, message.contains(GameParamDb.KEY_URL));
            assertTrue("user 要报：" + message, message.contains(GameParamDb.KEY_USER));
            assertTrue("password 要报：" + message, message.contains(GameParamDb.KEY_PASSWORD));
            assertTrue("env 要报：" + message, message.contains(GameParamDb.KEY_ENV));
        }
    }

    @Test
    public void notConfiguredMeansDisabled() {
        Optional<GameParamDb> db = GameParamDb.loadConfigured();

        assertTrue("没设 -D" + GameParamDb.CONFIG_PATH_PROPERTY + " 就是「不启用」（默认关闭）", db.isEmpty());
    }

    @Test
    public void driverIsLoadedExplicitlyAndFailureNamesTheClass() {
        // DriverManagerDataSource 自己不加载驱动，所以这里必须显式 Class.forName。
        // 不加载的报错是「No suitable driver found for jdbc:mysql://…」，指不到类名，
        // 而运维的第一反应会是「库没起来」。
        Properties properties = valid();
        properties.setProperty(GameParamDb.KEY_DRIVER, "com.example.NoSuchDriver");

        GameParamDb db = GameParamDb.parse(properties, source);
        try {
            db.dataSource();
            fail("驱动类不在 classpath 时必须抛，并在消息里指名类名");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("com.example.NoSuchDriver"));
        }
    }

    @Test
    public void driverMayBeOmitted() {
        Properties properties = valid();
        GameParamDb db = GameParamDb.parse(properties, source);

        assertEquals("不写 driver 就不显式加载（靠驱动的 META-INF/services）", "", db.driver());
    }
}
