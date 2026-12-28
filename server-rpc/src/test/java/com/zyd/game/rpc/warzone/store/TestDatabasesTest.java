package com.zyd.game.rpc.warzone.store;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link TestDatabases} 的纯函数部分：URL 换库名、占位符解析、Maven 过滤标记的加引号。
 *
 * <p>这三段都是「错一位就悄悄连错库 / 悄悄读到空口令」的地方，而且完全不需要数据库，
 * 所以在任何机器上都应该跑。
 */
public class TestDatabasesTest {

    @Test
    public void withDatabaseShouldReplaceNameAndKeepQuery() {
        assertEquals("jdbc:mysql://127.0.0.1:3306/platform_test_warzone?permitMysqlScheme=true&useSSL=false",
                TestDatabases.withDatabase(
                        "jdbc:mysql://127.0.0.1:3306/platform_config?permitMysqlScheme=true&useSSL=false",
                        TestDatabases.WARZONE_DATABASE));
    }

    @Test
    public void withDatabaseShouldAppendNameWhenUrlHasNoDatabase() {
        // 曾经的实现按「最后一个斜杠」找库名，会把 3306 后面的 // 当成库名前缀，拼出 jdbc:mysql://platform_warzone
        assertEquals("jdbc:mysql://127.0.0.1:3306/platform_test_warzone",
                TestDatabases.withDatabase("jdbc:mysql://127.0.0.1:3306", TestDatabases.WARZONE_DATABASE));
    }

    @Test
    public void databaseOfShouldReadNameWithoutQuery() {
        assertEquals("platform_config",
                TestDatabases.databaseOf("jdbc:mysql://h:3306/platform_config?useSSL=false"));
        assertEquals("platform_warzone", TestDatabases.databaseOf("jdbc:mysql://h:3306/platform_warzone"));
        assertEquals("", TestDatabases.databaseOf("jdbc:mysql://h:3306"));
    }

    @Test
    public void placeholderShouldFallBackToDefaultWhenEnvironmentIsAbsent() {
        assertEquals("platform_gm", TestDatabases.resolvePlaceholder(
                "${PLATFORM_TEST_UNSET_VAR_FOR_DATABASES:platform_gm}"));
        assertEquals("", TestDatabases.resolvePlaceholder("${PLATFORM_TEST_UNSET_VAR_FOR_DATABASES}"));
        assertEquals("plain", TestDatabases.resolvePlaceholder("plain"));
        assertEquals(null, TestDatabases.resolvePlaceholder(null));
    }

    @Test
    public void quoteFilterTokensShouldQuoteMavenTokensOnly() {
        String text = String.join("\n",
                "gm:",
                "  version: @project.version@",
                "  audit:",
                "    jdbc:",
                "      url: jdbc:mysql://h:3306/platform_gm",
                "      password: ${GM_AUDIT_DB_PASSWORD:pw}",
                "  quoted: '@already@'",
                "# 注释里的 @x@ 不是标量",
                "");
        String quoted = TestDatabases.quoteFilterTokens(text);

        assertTrue("Maven 过滤标记必须加引号（否则 YAML 解析直接失败）",
                quoted.contains("  version: '@project.version@'"));
        assertTrue("普通标量不许被改动",
                quoted.contains("      url: jdbc:mysql://h:3306/platform_gm"));
        assertTrue("占位符形式不需要加引号",
                quoted.contains("      password: ${GM_AUDIT_DB_PASSWORD:pw}"));
        assertTrue("已经加过引号的不许被二次包裹", quoted.contains("  quoted: '@already@'"));
    }
}
