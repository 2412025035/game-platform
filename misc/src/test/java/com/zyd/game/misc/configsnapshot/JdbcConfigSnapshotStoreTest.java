package com.zyd.game.misc.configsnapshot;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.OptionalLong;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.PlatformConfigFixture;

/**
 * <b>真实数据库上的快照发布链路</b>：验证 {@link JdbcConfigSnapshotStore} 的 SQL 与
 * {@code db/schema/11-platform_config.schema.sql} 里的 {@code config_snapshot} 真的对得上。
 *
 * <h2>它补的是纯逻辑用例补不到的那一段</h2>
 * 切换生效只有一条语句：
 * <pre>
 * UPDATE config_snapshot SET IsActive = (SnapshotId = ?) WHERE Env = ?
 * </pre>
 * 这条语句有三个只在真库上才成立（或才失败）的性质：MySQL 把比较结果当 0/1 赋给
 * {@code TINYINT}；{@code WHERE Env = ?} 决定它只影响本环境；一次往返完成「置 1 + 其余置 0」。
 * 把它们换成假实现去测，测到的是假实现的行为 —— 而线上读到「两份都生效」或
 * 「切了但旧的还生效」时，现象是「GM 切了，一半机器是新配置、一半还是旧的」。
 *
 * <h2>夹具</h2>
 * 建库与建表由 {@link PlatformConfigFixture} 负责，测试库是
 * {@code platform_test_configsnapshot}，<b>不会碰生产库</b>。
 * 缺 {@code -Dplatform.db.properties} 时整类跳过（见夹具注释）。
 */
public class JdbcConfigSnapshotStoreTest {

    /** 测试库名：与生产库 {@code platform_config} 分开，用例只在自己建的库里增删行。 */
    private static final String FIXTURE_DATABASE = "platform_test_configsnapshot";

    private static final String ENV = "dev";

    /** 2026-12-08 10:00 +08:00（固定时钟：排序断言必须可复现）。 */
    private static final long NOW = 1796695200000L;

    private static Jdbc jdbc;

    @BeforeClass
    public static void openDatabase() {
        jdbc = PlatformConfigFixture.open(FIXTURE_DATABASE);
    }

    @Before
    public void cleanTables() {
        // 夹具库按类共用，残留行会让「只应有一份生效」这类断言假红。
        jdbc.update("DELETE FROM config_snapshot");
    }

    private static ConfigSnapshotStore store() {
        return new JdbcConfigSnapshotStore(jdbc);
    }

    /** 64 位十六进制，用重复字符拼：既满足长度约束，又能在失败信息里一眼看出是哪一份。 */
    private static String snapshotId(char fill) {
        return String.valueOf(fill).repeat(64);
    }

    private static byte[] content(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static void save(String id, String text) {
        store().save(ENV, id, content(text), "gm", "工单 A-1", NOW);
    }

    private static OptionalLong isActive(String env, String id) {
        return jdbc.queryLong(
                "SELECT IsActive FROM config_snapshot WHERE Env = ? AND SnapshotId = ?", env, id);
    }

    private static OptionalLong rowCount() {
        return jdbc.queryLong("SELECT COUNT(*) FROM config_snapshot");
    }

    @Test
    public void savedSnapshotIsNotActiveUntilActivated() {
        String id = snapshotId('a');
        save(id, "v1");

        assertTrue("上传不等于生效：GM 上传后要显式切指针", store().active(ENV).isEmpty());
        ConfigSnapshot saved = store().bySnapshotId(ENV, id).orElseThrow();
        assertEquals(ENV, saved.env());
        assertEquals(id, saved.snapshotId());
        assertArrayEquals(content("v1"), saved.content());
        assertEquals("Bytes 列必须等于内容长度（页面用它显示体积）",
                content("v1").length, saved.bytes());
        assertEquals("gm", saved.operator());
        assertEquals("工单 A-1", saved.reason());
        assertEquals(NOW, saved.createdAtMs());
        assertFalse(saved.active());
    }

    @Test
    public void activateFlipsPointerAndClearsTheOther() {
        String first = snapshotId('a');
        String second = snapshotId('b');
        save(first, "v1");
        save(second, "v2");

        assertTrue(store().activate(ENV, first));
        assertEquals("切换后 active() 读到的就是它",
                first, store().active(ENV).orElseThrow().snapshotId());
        assertEquals(1L, isActive(ENV, first).orElseThrow());

        assertTrue(store().activate(ENV, second));
        assertEquals(second, store().active(ENV).orElseThrow().snapshotId());
        assertEquals("旧的必须被同一条 SQL 置 0：清不干净会出现两份都生效",
                0L, isActive(ENV, first).orElseThrow());
        assertEquals(1L, isActive(ENV, second).orElseThrow());
        assertEquals("生效行数恒为 1", 1L, jdbc.queryLong(
                "SELECT COUNT(*) FROM config_snapshot WHERE Env = ? AND IsActive = 1", ENV)
                .orElseThrow());
    }

    @Test
    public void rollbackPointsBackToAnOlderRow() {
        String buggy = snapshotId('a');
        String fixed = snapshotId('b');
        save(buggy, "bad");
        save(fixed, "good");

        assertTrue(store().activate(ENV, fixed));
        assertTrue("回滚 = 把指针指回旧行（旧行内容不受影响）", store().activate(ENV, buggy));

        ConfigSnapshot active = store().active(ENV).orElseThrow();
        assertEquals(buggy, active.snapshotId());
        assertArrayEquals(content("bad"), active.content());
        assertEquals(2L, rowCount().orElseThrow());
    }

    @Test
    public void activateUnknownSnapshotReturnsFalseAndKeepsPointer() {
        String known = snapshotId('a');
        save(known, "v1");
        assertTrue(store().activate(ENV, known));

        assertFalse("目标不存在时必须返回 false —— 不能吞成「切换成功」",
                store().activate(ENV, snapshotId('f')));
        assertEquals("失败的切换不许动指针",
                known, store().active(ENV).orElseThrow().snapshotId());
    }

    @Test
    public void reactivatingTheActiveSnapshotIsIdempotent() {
        String id = snapshotId('a');
        save(id, "v1");

        assertTrue(store().activate(ENV, id));
        assertTrue("重复点「发布」不该报错（页面会重试）", store().activate(ENV, id));
        assertEquals(id, store().active(ENV).orElseThrow().snapshotId());
        assertEquals(1L, isActive(ENV, id).orElseThrow());
    }

    @Test
    public void reuploadSameIdKeepsOriginalContent() {
        String id = snapshotId('a');
        save(id, "original");
        store().save(ENV, id, content("tampered"), "gm2", "工单 B-2", NOW + 60_000L);

        ConfigSnapshot stored = store().bySnapshotId(ENV, id).orElseThrow();
        assertArrayEquals("主键是内容哈希，同一 id 的行内容必然相同：后来的内容不能覆盖它",
                content("original"), stored.content());
        assertEquals("审计字段跟着后到者更新（谁最后上传的要看得到）", "gm2", stored.operator());
        assertEquals("工单 B-2", stored.reason());
        assertEquals(1L, rowCount().orElseThrow());
    }

    @Test
    public void environmentsAreIsolated() {
        String id = snapshotId('a');
        store().save(ENV, id, content("dev-v1"), "gm", "", NOW);
        store().save("prod", id, content("prod-v1"), "gm", "", NOW);

        assertTrue(store().activate(ENV, id));

        assertEquals("切 dev 不能让 prod 跟着生效", 0L, isActive("prod", id).orElseThrow());
        assertTrue(store().active("prod").isEmpty());
        assertArrayEquals("同一 id 在不同环境是两份独立内容",
                content("prod-v1"), store().bySnapshotId("prod", id).orElseThrow().content());
    }

    @Test
    public void largeContentRoundTripsThroughLongBlob() {
        // 1 MB 定长内容：LONGBLOB 读回时被截断或按字符集转码，都会在这里暴露。
        byte[] big = new byte[1_000_000];
        for (int i = 0; i < big.length; i++) {
            big[i] = (byte) (i * 31);
        }
        String id = snapshotId('c');
        store().save(ENV, id, big, "gm", "", NOW);

        ConfigSnapshot stored = store().bySnapshotId(ENV, id).orElseThrow();
        assertEquals(big.length, stored.bytes());
        assertArrayEquals(big, stored.content());
    }

    @Test
    public void activePrefersNewestWhenInvariantIsBroken() {
        // 表注释写明「同一 Env 只应有一行为 1」，但 MySQL 5.7 没有部分唯一索引能守住它。
        // 手工造出违规状态，确认读路径仍然给出确定答案（最新上传的那份），而不是随机挑一行。
        String older = snapshotId('a');
        String newer = snapshotId('b');
        jdbc.update("INSERT INTO config_snapshot (Env, SnapshotId, Content, Bytes, Operator, Reason,"
                        + " CreatedAtMs, IsActive) VALUES (?, ?, ?, ?, 'gm', '', ?, 1)",
                ENV, older, content("old"), content("old").length, NOW);
        jdbc.update("INSERT INTO config_snapshot (Env, SnapshotId, Content, Bytes, Operator, Reason,"
                        + " CreatedAtMs, IsActive) VALUES (?, ?, ?, ?, 'gm', '', ?, 1)",
                ENV, newer, content("new"), content("new").length, NOW + 1_000L);

        assertEquals("两份都生效时取最新上传的（可预测优于随机）",
                newer, store().active(ENV).orElseThrow().snapshotId());
    }

    @Test
    public void emptyEnvironmentHasNoActiveSnapshot() {
        Optional<ConfigSnapshot> active = store().active(ENV);
        assertTrue("全新环境没有生效快照是正常初始状态，不是错误", active.isEmpty());
    }
}
