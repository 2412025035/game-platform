package com.zyd.game.gameserver.ops.ddl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * {@link DdlScript} 的文件名解析：目标库、分片标记、种类闭集。
 *
 * <h2>为什么这些守卫值得存在</h2>
 * 脚本里不再写 {@code USE}，目标库只来自文件名。文件名写错（漏目标段、种类拼错）时
 * 若被「猜」成某个库名，执行器就会把表建到那个库上 —— 不报错、结构全错。
 * 所以解析失败必须响亮。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link DdlScript#KNOWN_KINDS} 校验删掉 → {@link #unknownKindIsRejected()} 红；
 * 把分片判断（{@code isShardToken}）删掉 → {@link #shardTokenMarksTheScriptAsSharded()} 红
 * （脚本会被当成单库脚本，{@code --scope=all} 时只跑在一个库上）。
 */
public class DdlScriptTest {

    @Test
    public void numberedFileParsesTargetAndKind() {
        DdlScript script = DdlScript.ofFile("13-platform_gm.schema.sql", "SELECT 1;");

        assertEquals("platform_gm", script.target());
        assertFalse("单库脚本不是分片", script.sharded());
        assertFalse(script.serverTarget());
    }

    @Test
    public void fileWithoutNumberPrefixParsesTheSameWay() {
        // 90-external/ 下是一个库一个文件，彼此没有先后依赖，不需要序号。
        DdlScript script = DdlScript.ofFile("user.schema.sql", "SELECT 1;");

        assertEquals("user", script.target());
        assertFalse(script.sharded());
    }

    @Test
    public void serverTargetMeansNoCatalogSwitch() {
        DdlScript script = DdlScript.ofFile("00-server.create-databases.sql", "CREATE DATABASE x;");

        assertNull("server 目标不切库", script.target());
        assertTrue(script.serverTarget());
        assertFalse("server 脚本不属于任何单库/分片批处理", script.appliesTo("resource"));
    }

    @Test
    public void shardTokenMarksTheScriptAsSharded() {
        DdlScript player = DdlScript.ofFile("20-user_z.schema.sql", "SELECT 1;");
        assertTrue(player.sharded());
        assertEquals("user_z", player.target());
        assertTrue("user_z7 是它的目标", player.appliesTo("user_z7"));
        assertFalse("zone_u18 不是", player.appliesTo("zone_u18"));
        assertFalse("user_z7_backup 不算（完整匹配）", player.appliesTo("user_z7_backup"));

        DdlScript zone = DdlScript.ofFile("21-zone_u.schema.sql", "SELECT 1;");
        assertTrue(zone.sharded());
        assertTrue(zone.appliesTo("zone_u18"));
        assertFalse(zone.appliesTo("user_z7"));
    }

    @Test
    public void unknownKindIsRejected() {
        try {
            DdlScript.ofFile("13-platform_gm.schma.sql", "SELECT 1;");
            fail("种类拼错必须失败（否则目标库照样被猜出来、错误被吞掉）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("schma"));
            assertTrue(expected.getMessage().contains("schema"));
        }
    }

    @Test
    public void missingKindIsRejected() {
        try {
            DdlScript.ofFile("05-resource.sql", "SELECT 1;");
            fail("缺种类段必须失败");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("05-resource.sql"));
        }
    }

    @Test
    public void nonSqlFileIsRejected() {
        try {
            DdlScript.ofFile("README.md", "x");
            fail("非 .sql 必须失败");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains(".sql"));
        }
    }

    @Test
    public void shardedScriptRequiresAShardToken() {
        try {
            DdlScript.ofExplicit("console", "SELECT 1;", "platform_gm", true);
            fail("sharded=true 但目标不是分片前缀必须失败");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains(DdlScript.SHARD_USER));
        }
    }
}
