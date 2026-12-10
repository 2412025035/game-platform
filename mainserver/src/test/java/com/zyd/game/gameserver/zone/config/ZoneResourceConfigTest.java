package com.zyd.game.gameserver.zone.config;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import static org.junit.Assert.*;

/**
 * {@link ZoneResourceConfig} 的纯逻辑部分（不需要库、不需要 Redis）。
 *
 * <h2>测什么、不测什么</h2>
 * 能测的是"配置解析与查询"：某个 userId 是否属于本单元、合服记录过滤、Redis 用途映射、
 * 一致性比较、区服挂载去重。**不测** {@code getZoneDb()} / {@code getRedisNode(...)} 的返回值 ——
 * 那两个要 {@code DbManager} / {@code RedisManager} 已初始化，属于基础设施链；
 * 它们的语义由真实库用例与启动日志覆盖。
 *
 * <h2>为什么"属于本单元"要单独钉</h2>
 * 它是登录校验（{@code AbstractLoginRegistrar}）与批量取数（{@code UserService}）的入口。
 * 口径是「id 的十进制前缀 = 原始区号，该区号要么是本单元活着的区服，要么是合服记录里并入的老区」。
 * 少掉后者 = 老区玩家登录被判成「不属于本单元」（{@code USER_NOT_EXISTS}），而配置看起来一切正常。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ZoneResourceConfig#isUserInZone(long)} 里的 {@code mergedAwayZoneIdSet.contains(key)}
 * 去掉 → {@link #mergedAwayZoneStillBelongsToTheUnit()} 红；改回即绿。
 */
public class ZoneResourceConfigTest {

    private static ZoneMergeRecord merge(String task, int toZoneRId) {
        return new ZoneMergeRecord(task, new Date(1_700_000_000_000L),
                Arrays.asList(60), toZoneRId, Arrays.asList(7), Arrays.asList(1, 2), true);
    }

    private static ZoneResourceConfig config(int id) {
        return new ZoneResourceConfig(id, "zone_db_" + id,
                "cache_redis1,counter_redis2", Arrays.asList(merge("t1", id), merge("t2", id + 1)));
    }

    private static ZoneResourceConfig unit(int id, ZoneConfig... zones) {
        ZoneResourceConfig config = new ZoneResourceConfig(id, "zone_db_" + id,
                "cache_redis1", Collections.<ZoneMergeRecord>emptyList());
        for (ZoneConfig zone : zones) {
            config.addZoneConfig(zone);
        }
        return config;
    }

    private static ZoneConfig zone(int zoneId, int resourceId) {
        return new ZoneConfig(zoneId, "s" + zoneId, 0, resourceId, new Date(1_700_000_000_000L),
                true, false, 0, 1000, 5000, new Date(1L), new Date(2L), new Date(1L), new Date(2L),
                "", "", new Date(1L), Collections.<String>emptySet(), 0);
    }

    @Test
    public void mergeRecordsAreFilteredByTargetResource() {
        ZoneResourceConfig config = config(70);
        assertEquals("只保留 toZoneRId == 本单元 的记录", 1, config.getZoneMergeRecordList().size());
        assertEquals("t1", config.getZoneMergeRecordList().get(0).taskIdentifier);
        assertTrue("列表只读", assertUnmodifiable(config.getZoneMergeRecordList()));
    }

    @Test
    public void aliveZonePlayersBelongToTheUnit() {
        ZoneResourceConfig config = unit(70, zone(7, 70), zone(8, 70));

        assertTrue("7 服玩家", config.isUserInZone(ZoneUserIdCodec.encode(7, 1)));
        assertTrue("8 服玩家", config.isUserInZone(ZoneUserIdCodec.encode(8, 9_999_999)));
        assertFalse("9 服不属于本单元", config.isUserInZone(ZoneUserIdCodec.encode(9, 1)));
        assertFalse("非法 id 返回 false（不抛）", config.isUserInZone(1L));
        assertFalse("序号为 0 不是合法编码", config.isUserInZone(7L * ZoneUserIdCodec.ZONE_STRIDE));
    }

    @Test
    public void mergedAwayZoneStillBelongsToTheUnit() {
        ZoneResourceConfig unit = new ZoneResourceConfig(70, "zone_db_70", "cache_redis1",
                Collections.singletonList(merge("t1", 70)));
        unit.addZoneConfig(zone(7, 70));

        assertTrue("合服记录里并入的老区 1 服玩家仍属于目标单元",
                unit.isUserInZone(ZoneUserIdCodec.encode(1, 1)));
        assertTrue("2 服同理", unit.isUserInZone(ZoneUserIdCodec.encode(2, 1)));
        assertFalse("没被并入的 3 服不属于本单元", unit.isUserInZone(ZoneUserIdCodec.encode(3, 1)));
    }

    @Test
    public void redisNodeTypesComeFromTheNamePrefix() {
        ZoneResourceConfig config = config(70);
        assertEquals("逗号拆分 + trim + 去重",
                Arrays.asList("cache_redis1", "counter_redis2"), config.getRedisNodeNameList());

        try {
            config.getRedisNode("session");
            fail("没配的用途必须抛，并在消息里列出已配置的用途");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带用途名：" + expected.getMessage(), expected.getMessage().contains("session"));
            assertTrue("消息要列出已配置的用途，否则排障还得回去看表：" + expected.getMessage(),
                    expected.getMessage().contains("cache"));
        }
    }

    @Test
    public void zoneConfigsAreAttachedOnceAndLinkBack() {
        ZoneResourceConfig config = config(70);
        ZoneConfig zone = zone(7, 70);

        config.addZoneConfig(zone);
        config.addZoneConfig(zone);

        assertEquals("同一个 zoneId 只收一次", Collections.singletonList(7), config.getZoneIdList());
        assertEquals(1, config.getZoneConfigList().size());
        assertEquals("挂载时回填反向链接（ZoneConfig#getResourceConfig）", config, zone.getResourceConfig());
    }

    @Test
    public void structuralConsistencyComparesDbNameRedisNodesAndNodeId() {
        ZoneResourceConfig base = config(70);
        ZoneResourceConfig same = config(70);
        assertTrue("内容相同即结构一致", base.isStructurallyConsistent(same));

        ZoneResourceConfig otherDb = new ZoneResourceConfig(70, "other_db",
                "cache_redis1,counter_redis2", Arrays.asList(merge("t1", 70), merge("t2", 71)));
        assertFalse("区服库名变了要重建（否则用错库）", base.isStructurallyConsistent(otherDb));

        ZoneResourceConfig otherRedis = new ZoneResourceConfig(70, "zone_db_70",
                "cache_redis2", Arrays.asList(merge("t1", 70), merge("t2", 71)));
        assertFalse("Redis 节点变了要重建（否则读写到旧分片）", base.isStructurallyConsistent(otherRedis));

        ZoneResourceConfig otherNode = new ZoneResourceConfig(70, "zone_db_70",
                "cache_redis1,counter_redis2", Arrays.asList(merge("t1", 70), merge("t2", 71)), 2);
        assertFalse("归属节点变了要重建（否则同一个单元被两个进程各写一份）",
                base.isStructurallyConsistent(otherNode));

        assertFalse("null 不算一致", base.isStructurallyConsistent(null));
        assertTrue("自己和自己一致", base.isStructurallyConsistent(base));
    }

    @Test
    public void structuralConsistencyIgnoresZoneListAndMergeRecords() {
        ZoneResourceConfig base = config(70);
        // 单元下的区服列表变了（加了一个服）：区服增删由逐服差异处理，单元不该为此重建
        ZoneResourceConfig withAnotherZone = config(70);
        withAnotherZone.addZoneConfig(zone(8, 70));
        assertTrue("zoneIdList 不参与结构比较", base.isStructurallyConsistent(withAnotherZone));

        // 只补一条合服记录：真实归属没变，不该踢人
        ZoneResourceConfig withMergeRecord = new ZoneResourceConfig(70, "zone_db_70",
                "cache_redis1,counter_redis2",
                Arrays.asList(merge("t1", 70), merge("t2", 71), merge("t9", 70)));
        assertTrue("合服记录不参与结构比较（变化仍打 WARN + 回调）",
                base.isStructurallyConsistent(withMergeRecord));
    }

    @Test
    public void blankListsBecomeEmpty() {
        ZoneResourceConfig config = new ZoneResourceConfig(70, "zone_db_70", "", null);
        assertTrue(config.getRedisNodeNameList().isEmpty());
        assertTrue(config.getZoneMergeRecordList().isEmpty());
        assertFalse("没有任何区服也没有老区 → 谁都不属于", config.isUserInZone(ZoneUserIdCodec.encode(7, 1)));
    }

    @Test
    public void parseDistinctTrimmedTrimsAndDeduplicates() {
        assertEquals(Arrays.asList("a", "b"), ZoneResourceConfig.parseDistinctTrimmed(" a , b ,a", ","));
        assertEquals("空串 → 空列表", Collections.emptyList(), ZoneResourceConfig.parseDistinctTrimmed("", ","));
        assertEquals("null → 空列表", Collections.emptyList(), ZoneResourceConfig.parseDistinctTrimmed(null, ","));
    }

    @Test
    public void toStringCarriesIdentityForDiagnostics() {
        String text = config(70).toString();
        assertTrue(text.contains("zoneResourceId=70"));
        assertTrue(text.contains("zone_db_70"));
    }

    private static boolean assertUnmodifiable(List<?> list) {
        try {
            @SuppressWarnings("unchecked")
            List<Object> mutable = (List<Object>) list;
            mutable.add(new Object());
            return false;
        } catch (UnsupportedOperationException expected) {
            return true;
        }
    }
}
