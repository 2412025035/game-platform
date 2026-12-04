package com.zyd.game.gameserver.ops.ddl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;

import org.junit.Test;

/**
 * {@link DdlBatchMain.Options} 的参数解析：必填项、重复 {@code --sql}、缺省值、未知参数。
 *
 * <h2>为什么未知参数要报错而不是忽略</h2>
 * 拼错的 {@code --dryrun}（少了连字符）若被忽略，工具会<b>真的执行 DDL</b> ——
 * 而运维以为自己在看计划。未知参数一律失败，是这条工具最重要的安全阀之一。
 *
 * <h2>敏感性（1:1）</h2>
 * 把未知参数分支改成忽略 → {@link #unknownArgumentIsRejected()} 红。
 */
public class DdlBatchMainTest {

    @Test
    public void parsesRequiredAndOptionalArguments() {
        DdlBatchMain.Options options = DdlBatchMain.Options.parse(new String[]{
                "--credentials=C:/secure/db.properties",
                "--sql=a.sql",
                "--sql=C:/sql/dir",
                "--scope=zone",
                "--app-scopes=mainserver/dev",
                "--dry-run",
                "--report=C:/out/report.txt"});

        assertEquals(DdlScope.ZONE, options.scope);
        assertTrue(options.dryRun);
        assertEquals("可重复的 --sql 保持给出顺序", 2, options.sqlPaths.size());
        assertEquals("a.sql", options.sqlPaths.get(0).getFileName().toString());
        assertEquals("dir", options.sqlPaths.get(1).getFileName().toString());
        assertEquals(List.of("mainserver", "dev"), List.of(options.appScopes));
        assertEquals("report.txt", options.report.getFileName().toString());
    }

    @Test
    public void defaultsAreAllScopeAndNotDryRun() {
        DdlBatchMain.Options options = DdlBatchMain.Options.parse(new String[]{
                "--credentials=db.properties", "--sql=a.sql"});

        assertEquals("缺省 scope=all（宁可多建，也不漏建）", DdlScope.ALL, options.scope);
        assertFalse("缺省不是 dry-run：不加开关就是要执行", options.dryRun);
        assertEquals("ddl-batch-report.txt", options.report.getFileName().toString());
        assertEquals(0, options.appScopes.length);
    }

    @Test
    public void sqlIsRequiredAndMissingCredentialsPointsAtOpsProperties() {
        try {
            DdlBatchMain.Options.parse(new String[]{"--sql=a.sql"});
            fail("没有 --credentials 且 ops.properties 也没配时必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--credentials"));
            assertTrue("提示里要给出 ops.properties 这条路：" + expected.getMessage(),
                    expected.getMessage().contains("ops.properties"));
        }
        try {
            DdlBatchMain.Options.parse(new String[]{"--credentials=db.properties"});
            fail("缺少 --sql 必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--sql"));
        }
    }

    @Test
    public void credentialsCanComeFromOpsEnvSystemProperty() {
        String previous = System.getProperty("ops.dbProperties");
        try {
            System.setProperty("ops.dbProperties", "C:/secure/db.properties");
            DdlBatchMain.Options options = DdlBatchMain.Options.parse(new String[]{"--sql=a.sql"});
            assertEquals("db.properties", options.credentials.getFileName().toString());
        } finally {
            if (previous == null) {
                System.clearProperty("ops.dbProperties");
            } else {
                System.setProperty("ops.dbProperties", previous);
            }
        }
    }

    @Test
    public void unknownArgumentIsRejected() {
        try {
            DdlBatchMain.Options.parse(new String[]{
                    "--credentials=db.properties", "--sql=a.sql", "--dryrun"});
            fail("拼错的参数必须报错：否则 --dryrun 会被忽略并真的执行 DDL");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--dryrun"));
        }
    }

    @Test
    public void emptyValuesAreRejected() {
        try {
            DdlBatchMain.Options.parse(new String[]{"--credentials=  ", "--sql=a.sql"});
            fail("空值必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--credentials"));
        }
        try {
            DdlBatchMain.Options.parse(new String[]{"--credentials=db.properties", "--sql="});
            fail("空 --sql 必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--sql"));
        }
    }

    @Test
    public void helpSkipsRequiredChecks() {
        DdlBatchMain.Options options = DdlBatchMain.Options.parse(new String[]{"--help"});

        assertTrue(options.help);
    }
}
