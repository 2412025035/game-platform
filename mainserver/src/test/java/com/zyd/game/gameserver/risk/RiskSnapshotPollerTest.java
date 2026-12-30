package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.Feature;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskSnapshot;
import com.zyd.game.risk.RiskWhitelist;

/** 轮询：正常发布、读失败保留旧快照、脏数据保留旧快照、空值为全放行。 */
public class RiskSnapshotPollerTest {

    @After
    public void reset() {
        RiskRuntime.reset();
    }

    /** 可编程的最小 RedisNode：只实现 get。 */
    private static RedisNode nodeReturning(String value, boolean fail) {
        return (RedisNode) java.lang.reflect.Proxy.newProxyInstance(
                RedisNode.class.getClassLoader(), new Class<?>[]{RedisNode.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("get")) {
                        if (fail) {
                            throw new IllegalStateException("redis down");
                        }
                        return value;
                    }
                    return null;
                });
    }

    @Test
    public void appliesSnapshotFromCache() {
        new RiskSnapshotPoller(nodeReturning("entity=u:5:L3_RESTRICT_FEATURE\ndisabled=MAIL\n", false)).run();

        assertEquals(RiskLevel.L3_RESTRICT_FEATURE, RiskRuntime.levelOf(5L));
        assertTrue(RiskRuntime.disabledFeatures().contains(Feature.MAIL));
    }

    @Test
    public void readFailureKeepsPreviousSnapshot() {
        RiskRuntime.apply(new RiskSnapshot(java.util.Set.of(Feature.TRADE), RiskWhitelist.EMPTY,
                java.util.Map.of(new com.zyd.game.risk.EntityKey("u", "9"), RiskLevel.L4_CHALLENGE)));
        new RiskSnapshotPoller(nodeReturning(null, true)).run();

        assertEquals("读失败不能清空旧数据", RiskLevel.L4_CHALLENGE, RiskRuntime.levelOf(9L));
        assertTrue(RiskRuntime.disabledFeatures().contains(Feature.TRADE));
    }

    @Test
    public void emptyValueClearsToPermissive() {
        RiskRuntime.apply(new RiskSnapshot(java.util.Set.of(Feature.TRADE), RiskWhitelist.EMPTY,
                java.util.Map.of(new com.zyd.game.risk.EntityKey("u", "9"), RiskLevel.L4_CHALLENGE)));
        new RiskSnapshotPoller(nodeReturning(null, false)).run();

        assertEquals(RiskLevel.L0_NORMAL, RiskRuntime.levelOf(9L));
        assertTrue(RiskRuntime.disabledFeatures().isEmpty());
    }

    @Test
    public void groupSelectsKey() {
        assertEquals("risk:snapshot:default", new RiskSnapshotPoller(nodeReturning(null, false)).key());
        assertEquals("risk:snapshot:zone-a",
                new RiskSnapshotPoller(nodeReturning(null, false), "zone-a").key());
    }

    @Test
    public void entityLevelAppliedFromSnapshot() {
        new RiskSnapshotPoller(nodeReturning("entity=a:9001:L4_CHALLENGE\n", false)).run();

        assertEquals(RiskLevel.L4_CHALLENGE, RiskRuntime.levelOf("a", "9001"));
        assertEquals("另一组不受影响", RiskLevel.L0_NORMAL, RiskRuntime.levelOf("a", "9002"));
    }
}
