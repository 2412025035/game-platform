package com.zyd.game.misc.configparam.publish;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.PlatformConfigFixture;

/**
 * <b>真实数据库上的覆盖写入</b>：验证「先撤销旧的、再插新的」这条规则在真库上成立，
 * 以及撤销<b>不删行</b>。
 *
 * <h2>为什么必须连真库</h2>
 * 这里守的是 {@code UPDATE ... WHERE IsActive = 1} 的<b>受影响行数</b>与两次写入后的行状态。
 * 假库（H2 之类）在「条件更新返回几行」「同一键多行历史」这两件事上给不出生产同款答案，
 * 而这两件事正是「同一键同时只有一条生效覆盖」的全部依据。
 *
 * <h2>2026-12-10：到期那两条已删除</h2>
 * 覆盖不再有 {@code ExpireAtMs}，所以 {@code expiredTargetIsRejectedBeforeWriting} 整条删掉；
 * 同时新增 {@code createdAtIsWritten}（页面要显示「已生效多久」，那一列必须真的写进去）。
 *
 * <h2>夹具</h2>
 * 建库与建表由 {@link PlatformConfigFixture} 负责（与读取侧、玩法配置那两组用例共用），
 * 测试库是 {@code platform_test_configparam_publish}，<b>不会碰生产库</b>。
 */
public class JdbcConfigParamOverrideWriterTest {

    private static final String FIXTURE_DATABASE = "platform_test_configparam_publish";

    private static final String ENV = "dev";

    /** 2026-11-27 16:00 +08:00 */
    private static final long NOW = 1795766400000L;

    private static Jdbc jdbc;

    private static JdbcConfigParamOverrideWriter writer;

    @BeforeClass
    public static void openDatabase() {
        jdbc = PlatformConfigFixture.open(FIXTURE_DATABASE);
        writer = new JdbcConfigParamOverrideWriter(jdbc);
    }

    @Before
    public void cleanTables() {
        jdbc.update("DELETE FROM config_override");
    }

    private static List<Map<String, Object>> rows() {
        return jdbc.query("SELECT Id, ParamValue, Operator, IsActive, CreatedAtMs FROM config_override"
                        + " ORDER BY Id",
                resultSet -> Map.<String, Object>of(
                        "id", resultSet.getLong(1),
                        "value", resultSet.getString(2),
                        "operator", resultSet.getString(3),
                        "active", resultSet.getInt(4),
                        "createdAtMs", resultSet.getLong(5)));
    }

    @Test
    public void firstOverrideRevokesNothingAndIsActive() {
        int revoked = writer.override(ENV, "activity", "openCost", "180", "ops", "工单 A-1", NOW);

        assertEquals("第一次写没有旧覆盖可撤销", 0, revoked);
        List<Map<String, Object>> rows = rows();
        assertEquals(1, rows.size());
        assertEquals("180", rows.get(0).get("value"));
        assertEquals("ops", rows.get(0).get("operator"));
        assertEquals(1, rows.get(0).get("active"));
    }

    @Test
    public void createdAtIsWrittenSoThePageCanShowItsAge() {
        writer.override(ENV, "activity", "openCost", "180", "ops", "工单 A-1", NOW);

        assertEquals("写入时刻必须落库（否则页面算不出「已生效多久」）",
                NOW, rows().get(0).get("createdAtMs"));
    }

    @Test
    public void secondOverrideRevokesTheOldOneAndKeepsHistory() {
        writer.override(ENV, "activity", "openCost", "180", "ops", "第一次", NOW);
        int revoked = writer.override(ENV, "activity", "openCost", "170", "ops", "第二次", NOW + 1000L);

        assertEquals("旧的那条要被撤销", 1, revoked);
        List<Map<String, Object>> rows = rows();
        assertEquals("历史不删：两行都在", 2, rows.size());
        assertEquals("旧的被置 0", 0, rows.get(0).get("active"));
        assertEquals("新的生效", 1, rows.get(1).get("active"));
        assertEquals("170", rows.get(1).get("value"));
    }

    @Test
    public void revokeTurnsOffActiveRowWithoutDeletingIt() {
        writer.override(ENV, "activity", "openCost", "180", "ops", "工单 A-1", NOW);

        int revoked = writer.revoke(ENV, "activity", "openCost");

        assertEquals(1, revoked);
        List<Map<String, Object>> rows = rows();
        assertEquals("撤销不删行（覆盖表是「谁改过什么」的记录）", 1, rows.size());
        assertEquals(0, rows.get(0).get("active"));
    }

    @Test
    public void revokeWithoutActiveOverrideReportsZero() {
        assertEquals("没有生效覆盖时撤销要如实回 0（页面据此说「没改到」）",
                0, writer.revoke(ENV, "activity", "openCost"));
    }

    @Test
    public void otherEnvironmentsAreUntouched() {
        writer.override(ENV, "activity", "openCost", "180", "ops", "dev 的", NOW);
        writer.override("prod", "activity", "openCost", "999", "ops", "prod 的", NOW);

        int revoked = writer.override(ENV, "activity", "openCost", "170", "ops", "dev 改", NOW + 1000L);

        assertEquals("只撤销本环境的那条", 1, revoked);
        long prodActive = jdbc.query("SELECT COUNT(*) FROM config_override"
                        + " WHERE Env = 'prod' AND IsActive = 1",
                resultSet -> resultSet.getLong(1)).get(0);
        assertEquals("别的环境的覆盖不能被碰", 1L, prodActive);
    }

    @Test
    public void blankOperatorIsRejected() {
        try {
            writer.override(ENV, "activity", "openCost", "180", " ", "工单", NOW);
            fail("没有操作员的覆盖无法追责");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("操作员"));
        }
    }

    @Test
    public void nullValueIsRejected() {
        try {
            writer.override(ENV, "activity", "openCost", null, "ops", "工单", NOW);
            fail("覆盖值不能为 null（空串才是合法的「清空」）");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("null"));
        }
        assertEquals("被拒的写入不能留行", 0, rows().size());
    }
}