package com.zyd.game.gameserver.db.group;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.gameserver.db.config.ConnPoolSpec;
import com.zyd.game.gameserver.db.config.DbGroupSpec;
import com.zyd.game.gameserver.db.config.DbSpec;

/**
 * {@link DbSelector#validate} 的启动期守卫：<b>结构性错误抛、覆盖不足告警</b>。
 *
 * <h2>为什么必须有</h2>
 * 分段+哈希的公式 {@code index = id / segmentedStep}、{@code hash = id % segmentedStep % hashDivisor}
 * 假定每个分段下有 hash 0..hashDivisor-1。参数写错时不报错，只是运行期某个 id 选不到库
 * （{@code select} 返回 null）—— 调用方要么 NPE，要么静默丢数据。本用例把「写错就吵」钉住。
 *
 * <h2>敏感性（1:1）</h2>
 * 把缺 hash 的告警删掉 → {@link #missingHashIsReportedAsWarning()} 红；
 * 把重复 hash 的抛掉 → {@link #duplicateHashIsAStructuralError()} 红；
 * 把 availableIdRanges 覆盖检查删掉 → {@link #rangeCoveringUnregisteredSegmentIsReported()} 红。
 */
public class DbSelectorValidateTest {

    private static final String ID_SEGMENT_HASH = "com.zyd.game.gameserver.db.runtime.IdSegmentHashDbGroup";

    private static final String ID_SINGLE = "com.zyd.game.gameserver.db.runtime.IdSingleDbGroup";

    @Test
    public void consistentSegmentHashHasNoWarnings() {
        // 分段 0..1 各有 hash 0..1，availableIdRanges 只覆盖到分段 1 → 自洽
        List<String> warnings = DbSelector.validate(segmentHash("2", "0-1000000",
                "g_0_0", "g_0_1", "g_1_0", "g_1_1"));
        assertTrue("完整登记时不应有告警：" + warnings, warnings.isEmpty());
    }

    @Test
    public void rangeCoveringUnregisteredSegmentIsReported() {
        // availableIdRanges 覆盖到分段 0..2，但只登记了 0..1 → 必须告警（而不是启动失败）
        List<String> warnings = DbSelector.validate(segmentHash("2", "0-2000000", "g_0_0", "g_0_1", "g_1_0", "g_1_1"));
        assertEquals("应有一条区段覆盖告警：" + warnings, 1, warnings.size());
        assertTrue("要点出是 availableIdRanges：" + warnings, warnings.get(0).contains("availableIdRanges"));
        assertTrue("要列出需要哪些分段：" + warnings, warnings.get(0).contains("0..2"));
    }

    @Test
    public void missingHashIsReportedAsWarning() {
        List<String> warnings = DbSelector.validate(segmentHash("2", "0-1000000", "g_0_0", "g_1_0", "g_1_1"));
        assertEquals("分段 0 缺 hash 1，应有一条告警：" + warnings, 1, warnings.size());
        assertTrue("要指名缺哪个 hash：" + warnings, warnings.get(0).contains("hash"));
        assertTrue("要指名库组：" + warnings, warnings.get(0).contains("g"));
    }

    @Test
    public void duplicateHashIsAStructuralError() {
        try {
            DbSelector.validate(segmentHash("2", "0-2000000", "g_0_0", "g_0_0", "g_0_1"));
            fail("同一分段重复登记同一个 hash 必须抛");
        } catch (IllegalStateException expected) {
            assertTrue("要指名库组与分段：" + expected.getMessage(),
                    expected.getMessage().contains("g") && expected.getMessage().contains("hash"));
        }
    }

    @Test
    public void nonPositiveHashDivisorIsAStructuralError() {
        try {
            DbSelector.validate(segmentHash("0", "0-2000000", "g_0_0"));
            fail("hashDivisor=0 必须抛（公式里要除它）");
        } catch (IllegalStateException expected) {
            assertTrue("要指名参数：" + expected.getMessage(), expected.getMessage().contains("hashDivisor"));
        }
    }

    @Test
    public void badIdSingleNameIsAStructuralError() {
        try {
            DbSelector.validate(idSingle("g", "notmatching"));
            fail("IdSingleDbGroup 的库名必须是「组名_index」，否则选库算法解析不出来");
        } catch (IllegalStateException expected) {
            assertTrue("要点名命名规则：" + expected.getMessage(), expected.getMessage().contains("组名_index"));
        }
    }

    private static DbGroupSpec segmentHash(String hashDivisor, String availableIdRanges, String... aliases) {
        Map<String, String> props = new LinkedHashMap<String, String>();
        props.put("segmentedStep", "1000000");
        props.put("hashDivisor", hashDivisor);
        props.put("availableIdRanges", availableIdRanges);
        return group(ID_SEGMENT_HASH, "g", props, aliases);
    }

    private static DbGroupSpec idSingle(String groupName, String... aliases) {
        return group(ID_SINGLE, groupName, Collections.<String, String>emptyMap(), aliases);
    }

    private static DbGroupSpec group(String className, String groupName, Map<String, String> props,
                                     String... aliases) {
        List<DbSpec> dbs = new ArrayList<DbSpec>();
        for (String alias : aliases) {
            dbs.add(new DbSpec(alias, alias, groupName, false, false, false,
                    Collections.<ConnPoolSpec>emptyList()));
        }
        return new DbGroupSpec(className, groupName, props, dbs);
    }
}
