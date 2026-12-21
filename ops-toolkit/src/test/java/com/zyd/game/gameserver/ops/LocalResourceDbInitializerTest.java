package com.zyd.game.gameserver.ops;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.file.Path;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * {@link LocalResourceDbInitializer} 的纯逻辑部分：参数解析、目录解析、库名前缀改写。
 *
 * <h2>为什么不连库测</h2>
 * 建库要真实 MySQL 与仓库外口令（驱动也不在本模块依赖里）。这里只钉住「决定去哪、跑哪些脚本」
 * 的那几步 —— 它们错了的表现是「建出来的库不对」，而那比连不上库难查得多。
 *
 * <h2>敏感性（1:1）</h2>
 * 去掉 {@code --db-properties} 的必填检查 → {@link #dbPropertiesIsRequired()} 红；
 * 让 {@link LocalResourceDbInitializer#resolveSchemaDir} 不检查 {@code *.sql} → {@link #directoryWithoutSqlIsRejected()} 红。
 */
public class LocalResourceDbInitializerTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void dbPropertiesIsRequired() {
        try {
            LocalResourceDbInitializer.Options.parse(new String[]{});
            fail("缺少 --db-properties 必须报错（没有它不知道连哪个库）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--db-properties"));
        }
    }

    @Test
    public void defaultsAreDbDirAndLocalOnly() {
        LocalResourceDbInitializer.Options options =
                LocalResourceDbInitializer.Options.parse(new String[]{"--db-properties=db.properties"});

        // 缺省是 game-platform/db（可能是相对 "db"、"..\db"，也可能是探测到的绝对路径；
        // 判据是「目录名是 db」，而不是「字符串必须等于 db」）。
        assertEquals("db", options.platformDbDir.getFileName().toString());
        assertFalse("默认只允许本机", options.allowRemote);
    }

    @Test
    public void recreateArgumentIsRejectedWithStrictReplacement() {
        try {
            LocalResourceDbInitializer.Options.parse(new String[]{
                    "--db-properties=db.properties", "--recreate"});
            fail("旧的无令牌 --recreate 必须被拒绝：删档只能走 RecreateServerMain");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("RecreateServerMain"));
            assertTrue(expected.getMessage().contains("--scope"));
            assertTrue(expected.getMessage().contains("--confirm"));
        }
    }

    @Test
    public void unknownArgumentIsRejected() {
        try {
            LocalResourceDbInitializer.Options.parse(new String[]{"--db-properties=db.properties", "--recreat"});
            fail("拼错的参数必须报错：否则 --recreat 会被忽略、库不重建而工具报成功");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("--recreat"));
        }
    }

    @Test
    public void resolvesSchemaSubdirectoryOrTheDirectoryItself() throws IOException {
        Path root = folder.newFolder("db").toPath();
        Path schema = folder.newFolder("db", "schema").toPath();
        folder.newFile("db/schema/05-x.sql");

        assertEquals("传 game-platform/db 时落到它的 schema/", schema, LocalResourceDbInitializer.resolveSchemaDir(root));
        assertEquals("传 schema/ 本身也认", schema, LocalResourceDbInitializer.resolveSchemaDir(schema));
    }

    @Test
    public void directoryWithoutSqlIsRejected() throws IOException {
        Path empty = folder.newFolder("empty").toPath();

        try {
            LocalResourceDbInitializer.resolveSchemaDir(empty);
            fail("一个 *.sql 都没有必须报错（静默跑 0 个脚本会被读成「库建好了」）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("建表脚本目录"));
        }
    }

    @Test
    public void legacyPrefixIsRejectedNotRewritten() {
        try {
            LocalResourceDbInitializer.rejectLegacyNames(
                    "CREATE DATABASE `pjc5_resource`", "03-resource.schema.sql");
            fail("旧的 pjc5_ 前缀必须报错，而不是被静默改写");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("pjc5_"));
        }
        assertEquals("CREATE DATABASE `resource`",
                LocalResourceDbInitializer.rejectLegacyNames(
                        "CREATE DATABASE `resource`", "03-resource.schema.sql"));
    }
}
