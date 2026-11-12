package com.zyd.game.rpc.warzone.publish;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.file.Path;
import java.time.ZoneOffset;
import java.util.Properties;

import org.junit.Test;

/**
 * {@link PublishProcessConfig} 的<b>键表契约</b>：缺键一次报全、可选键有默认值、非法值指名键名。
 *
 * <p><b>为什么这些断言值得写</b>：配置类出错的形态是「进程起来了，但按别人的口径在发版本」——
 * 时区配错让周期键差一天、{@code prepareByMs >= leadTimeMs} 让每一期都在截止后才被允许发布、
 * 可选键拼错静默落到默认值。这三种都不会在启动时报错，只能靠「解析结果 == 期望值」来钉。
 */
public class PublishProcessConfigTest {

    private static final Path SOURCE = Path.of("publish.properties");

    @Test
    public void shouldParseACompleteConfiguration() {
        Properties properties = complete();

        PublishProcessConfig config = PublishProcessConfig.parse(properties, SOURCE);

        WarZonePublishRole.Config role = config.role();
        assertEquals("ranking", role.purpose());
        assertEquals(ZoneOffset.ofHours(8), role.offset());
        assertEquals(1, role.periodDays());
        assertEquals(259_200_000L, role.leadTimeMs());
        assertEquals(86_400_000L, role.prepareByMs());
        assertEquals(5_000L, role.tickIntervalMs());
        assertEquals(9527, role.grpcPort());

        assertEquals("jdbc:mysql://db:3306/platform_warzone", config.warzone().url());
        assertEquals("app", config.warzone().user());
        assertEquals("secret", config.warzone().password());
        assertEquals("com.mysql.cj.jdbc.Driver", config.warzone().driver());
        assertEquals("资源库", config.directory().label());
        assertEquals("jdbc:mysql://db:3306/resource", config.directory().url());
        assertEquals(SOURCE, config.source());
    }

    @Test
    public void shouldDefaultOptionalKeys() {
        Properties properties = complete();
        properties.remove(PublishProcessConfig.KEY_TICK_INTERVAL_MS);
        properties.remove(PublishProcessConfig.KEY_GRPC_PORT);
        properties.remove(PublishProcessConfig.KEY_DRIVER);
        properties.remove(PublishProcessConfig.KEY_DIRECTORY_USER);
        properties.remove(PublishProcessConfig.KEY_DIRECTORY_PASSWORD);
        properties.remove(PublishProcessConfig.KEY_DIRECTORY_DRIVER);

        PublishProcessConfig config = PublishProcessConfig.parse(properties, SOURCE);

        assertEquals("缺省 60 秒（用户 2026-11-04 拍板的部署形态）",
                PublishProcessConfig.DEFAULT_TICK_INTERVAL_MS, config.role().tickIntervalMs());
        assertEquals("缺省不对外提供服务（grpcPort=0 只跑调度）",
                PublishProcessConfig.DEFAULT_GRPC_PORT, config.role().grpcPort());
        assertEquals(PublishProcessConfig.DEFAULT_DRIVER, config.warzone().driver());
        assertEquals("资源库默认用发布库的账号", "app", config.directory().user());
        assertEquals("资源库默认用发布库的口令", "secret", config.directory().password());
        assertEquals("资源库默认用发布库的驱动", PublishProcessConfig.DEFAULT_DRIVER, config.directory().driver());
    }

    @Test
    public void shouldReportEveryMissingKeyAtOnce() {
        try {
            PublishProcessConfig.parse(new Properties(), SOURCE);
            fail("空配置必须抛异常");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            for (String key : new String[] {PublishProcessConfig.KEY_PURPOSE, PublishProcessConfig.KEY_ZONE,
                    PublishProcessConfig.KEY_PERIOD_DAYS, PublishProcessConfig.KEY_LEAD_TIME_MS,
                    PublishProcessConfig.KEY_PREPARE_BY_MS, PublishProcessConfig.KEY_URL,
                    PublishProcessConfig.KEY_USER, PublishProcessConfig.KEY_PASSWORD,
                    PublishProcessConfig.KEY_DIRECTORY_URL}) {
                // 断言带引号的形式：只判子串会被文件名/路径里的字（例如 warzone）蒙混过关 ——
                // 本轮敏感性验证就踩到过：把 zone 改成默认值后这条用例仍然全绿。
                assertTrue("报错必须一次列出「" + key + "」，实际：" + message, message.contains("「" + key + "」"));
            }
            assertTrue("报错要带文件路径（否则不知道改哪个文件）", message.contains(SOURCE.toAbsolutePath()
                    .normalize().toString()));
        }
    }

    @Test
    public void shouldRejectUnknownKeysWithTheKnownList() {
        Properties properties = complete();
        properties.setProperty("tickIntervallMs", "5000");

        try {
            PublishProcessConfig.parse(properties, SOURCE);
            fail("拼错的键必须报错，不能静默落到默认值");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            assertTrue("要回显拼错的键，实际：" + message, message.contains("tickIntervallMs"));
            assertTrue("要列出已知键（照着抄一行就能改），实际：" + message,
                    message.contains(PublishProcessConfig.KEY_TICK_INTERVAL_MS));
        }
    }

    @Test
    public void shouldRejectPrepareByNotBeforeLeadTime() {
        Properties properties = complete();
        properties.setProperty(PublishProcessConfig.KEY_LEAD_TIME_MS, "1000");
        properties.setProperty(PublishProcessConfig.KEY_PREPARE_BY_MS, "1000");

        try {
            PublishProcessConfig.parse(properties, SOURCE);
            fail("prepareByMs >= leadTimeMs 时允许发布的时间窗为空，必须报错");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            assertTrue(message.contains(PublishProcessConfig.KEY_PREPARE_BY_MS));
            assertTrue(message.contains(PublishProcessConfig.KEY_LEAD_TIME_MS));
        }
    }

    @Test
    public void shouldRejectMalformedNumbersAndZoneNamingTheKey() {
        Properties properties = complete();
        properties.setProperty(PublishProcessConfig.KEY_PERIOD_DAYS, "每天");
        properties.setProperty(PublishProcessConfig.KEY_ZONE, "Asia/Shanghai");
        properties.setProperty(PublishProcessConfig.KEY_GRPC_PORT, "70000");

        try {
            PublishProcessConfig.parse(properties, SOURCE);
            fail("非法值必须报错");
        } catch (IllegalArgumentException expected) {
            String message = expected.getMessage();
            assertTrue("要指名 periodDays，实际：" + message, message.contains(PublishProcessConfig.KEY_PERIOD_DAYS));
            assertTrue("地区时区不接受（周期边界不能随夏令时变化），实际：" + message,
                    message.contains(PublishProcessConfig.KEY_ZONE));
            assertTrue("要指名 grpcPort，实际：" + message, message.contains(PublishProcessConfig.KEY_GRPC_PORT));
        }
    }

    @Test
    public void shouldAcceptUtcSpellingAndRejectEmptyPurpose() {
        Properties properties = complete();
        properties.setProperty(PublishProcessConfig.KEY_ZONE, "UTC");
        properties.setProperty(PublishProcessConfig.KEY_PURPOSE, "   ");

        try {
            PublishProcessConfig.parse(properties, SOURCE);
            fail("purpose 全空白必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains(PublishProcessConfig.KEY_PURPOSE));
        }

        properties.setProperty(PublishProcessConfig.KEY_PURPOSE, "ranking");
        assertEquals(ZoneOffset.UTC, PublishProcessConfig.parse(properties, SOURCE).role().offset());
    }

    @Test
    public void passwordKeyMustExistButMayBeEmpty() {
        Properties properties = complete();
        properties.setProperty(PublishProcessConfig.KEY_PASSWORD, "");
        properties.remove(PublishProcessConfig.KEY_DIRECTORY_PASSWORD);

        PublishProcessConfig config = PublishProcessConfig.parse(properties, SOURCE);
        assertEquals("空口令是合法部署", "", config.warzone().password());
        assertEquals("资源库口令默认跟随发布库（也是空）", "", config.directory().password());

        properties.remove(PublishProcessConfig.KEY_PASSWORD);
        try {
            PublishProcessConfig.parse(properties, SOURCE);
            fail("漏写口令键与空口令是两件事，漏写必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains(PublishProcessConfig.KEY_PASSWORD));
        }
    }

    @Test
    public void toStringMustNotLeakPasswords() {
        String text = PublishProcessConfig.parse(complete(), SOURCE).toString();

        assertFalse("口令不能出现在任何位置，实际：" + text, text.contains("secret"));
        assertTrue("要留 url（排查连错库靠它）", text.contains("jdbc:mysql://db:3306/platform_warzone"));
    }

    private static Properties complete() {
        Properties properties = new Properties();
        properties.setProperty(PublishProcessConfig.KEY_PURPOSE, "ranking");
        properties.setProperty(PublishProcessConfig.KEY_ZONE, "+08:00");
        properties.setProperty(PublishProcessConfig.KEY_PERIOD_DAYS, "1");
        properties.setProperty(PublishProcessConfig.KEY_LEAD_TIME_MS, "259200000");
        properties.setProperty(PublishProcessConfig.KEY_PREPARE_BY_MS, "86400000");
        properties.setProperty(PublishProcessConfig.KEY_TICK_INTERVAL_MS, "5000");
        properties.setProperty(PublishProcessConfig.KEY_GRPC_PORT, "9527");
        properties.setProperty(PublishProcessConfig.KEY_URL, "jdbc:mysql://db:3306/platform_warzone");
        properties.setProperty(PublishProcessConfig.KEY_USER, "app");
        properties.setProperty(PublishProcessConfig.KEY_PASSWORD, "secret");
        properties.setProperty(PublishProcessConfig.KEY_DRIVER, "com.mysql.cj.jdbc.Driver");
        properties.setProperty(PublishProcessConfig.KEY_DIRECTORY_URL, "jdbc:mysql://db:3306/resource");
        properties.setProperty(PublishProcessConfig.KEY_DIRECTORY_USER, "app");
        properties.setProperty(PublishProcessConfig.KEY_DIRECTORY_PASSWORD, "secret");
        properties.setProperty(PublishProcessConfig.KEY_DIRECTORY_DRIVER, "com.mysql.cj.jdbc.Driver");
        return properties;
    }
}
