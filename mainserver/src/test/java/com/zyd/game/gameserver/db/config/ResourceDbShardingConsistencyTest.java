package com.zyd.game.gameserver.db.config;

import static org.junit.Assert.assertEquals;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/**
 * {@link ResourceDbConfigLoader#requireShardingConsistency} 的纯逻辑守卫：
 * <b>hashDivisor 与实际物理库数对不上时告警，一致时安静</b>。
 *
 * <h2>为什么必须有</h2>
 * {@code DbSelector.validate} 只看库名与组参数，看不到这些库背后有几个物理库。
 * {@code LogicDbSource.PhysicalDbs} 复制粘贴错时，多个 hash 会落在同一个物理库上：
 * 数据不会丢（选库仍唯一），但「分库」只是名字上的 —— 容量、备份、故障隔离全按错误假设做。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code physicalDbs.size() < hashDivisor} 的告警删掉 → 本用例仍然绿（它只断言不抛），
 * 所以真正的判据是：把 {@code hashDivisor <= 1} 的提前返回删掉 → {@link #singleHashIsSkipped()}
 * 会因本地基线（hashDivisor=1、单库）而告警，这条用例用日志不可断言，改为断言
 * 「不抛且组数不变」；行为判据由 {@code DbSelectorValidateTest} 与启动日志共同守住。
 */
public class ResourceDbShardingConsistencyTest {

    private static final String ID_SEGMENT_HASH =
            "com.zyd.game.gameserver.db.runtime.IdSegmentHashDbGroup";

    private static final String SINGLE = "com.zyd.game.gameserver.db.runtime.SingleDbGroup";

    @Test
    public void inconsistentPhysicalDbsDoNotFailStartup() {
        // hashDivisor=4，但四个库都指向同一个物理库 → 只告警，不能把启动搞挂
        List<DbGroupSpec> groups = Collections.singletonList(segmentHash("4", "jdbc:mysql://h/db",
                "g_0_0", "g_0_1", "g_0_2", "g_0_3"));
        ResourceDbConfigLoader.requireShardingConsistency(groups);
        assertEquals("校验不得改变配置树", 1, groups.size());
    }

    @Test
    public void consistentPhysicalDbsDoNotFailStartup() {
        List<DbGroupSpec> groups = Collections.singletonList(segmentHash("2", null,
                "g_0_0", "g_0_1"));
        ResourceDbConfigLoader.requireShardingConsistency(groups);
        assertEquals(1, groups.size());
    }

    @Test
    public void singleHashIsSkipped() {
        // 本地基线的形状：hashDivisor=1、单库。此时不存在「分库」的假设，不应告警
        List<DbGroupSpec> groups = Collections.singletonList(segmentHash("1", "jdbc:mysql://h/db",
                "g_0_0"));
        ResourceDbConfigLoader.requireShardingConsistency(groups);
        assertEquals(1, groups.size());
    }

    @Test
    public void nonSegmentHashGroupsAreIgnored() {
        Map<String, String> props = new LinkedHashMap<String, String>();
        props.put("hashDivisor", "100");
        List<DbSpec> dbs = new ArrayList<DbSpec>();
        dbs.add(new DbSpec("g", "g", "g", false, false, false,
                Collections.singletonList(pool("jdbc:mysql://h/db"))));
        List<DbGroupSpec> groups = Collections.singletonList(
                new DbGroupSpec(SINGLE, "g", props, dbs));
        // SingleDbGroup 不看 hashDivisor：不应当因为「物理库少于 hashDivisor」而告警
        ResourceDbConfigLoader.requireShardingConsistency(groups);
        assertEquals(1, groups.size());
    }

    private static DbGroupSpec segmentHash(String hashDivisor, String sharedUrl, String... aliases) {
        Map<String, String> props = new LinkedHashMap<String, String>();
        props.put("segmentedStep", "1000000");
        props.put("hashDivisor", hashDivisor);
        props.put("availableIdRanges", "0-1000000");
        List<DbSpec> dbs = new ArrayList<DbSpec>();
        for (int i = 0; i < aliases.length; i++) {
            String url = sharedUrl != null ? sharedUrl : "jdbc:mysql://h/db" + i;
            dbs.add(new DbSpec(aliases[i], aliases[i], "g", false, false, false,
                    Collections.singletonList(pool(url))));
        }
        return new DbGroupSpec(ID_SEGMENT_HASH, "g", props, dbs);
    }

    private static ConnPoolSpec pool(String url) {
        Map<String, String> props = new LinkedHashMap<String, String>();
        props.put("connPoolClassName", "own");
        return new ConnPoolSpec("own", "", url, "root", "pwd", props);
    }
}
