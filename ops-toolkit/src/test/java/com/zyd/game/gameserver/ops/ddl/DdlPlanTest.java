package com.zyd.game.gameserver.ops.ddl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/**
 * {@link DdlPlan} 的分组、去重与排序。
 *
 * <h2>为什么排序要钉</h2>
 * 执行顺序决定「失败时剩余未执行清单」的内容。顺序不稳定会让同一批脚本两次运行产生不同的报告，
 * 而运维会拿报告做断点续跑的依据 —— 顺序跳动等于让人重新判断一遍。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link DdlPlan#of} 里的库名去重（{@code TreeSet}）换成 {@code ArrayList} →
 * {@link #databasesAreDeduplicatedAndSorted()} 红。
 */
public class DdlPlanTest {

    private static DdlInstance instance(String host) {
        return DdlInstance.of("jdbc:mysql://" + host + ":3306/", "ddl", "pwd");
    }

    @Test
    public void databasesAreDeduplicatedAndSorted() {
        Map<DdlInstance, List<String>> raw = new LinkedHashMap<DdlInstance, List<String>>();
        raw.put(instance("db1"), Arrays.asList("user_z9", "user_z7", "user_z9", " "));

        DdlPlan plan = DdlPlan.of(raw);

        assertEquals(1, plan.instanceCount());
        assertEquals("去重 + 升序，空白项丢掉", List.of("user_z7", "user_z9"), plan.databasesOf(instance("db1")));
        assertEquals(2, plan.databaseCount());
    }

    @Test
    public void instancesAreOrderedByDisplayName() {
        Map<DdlInstance, List<String>> raw = new LinkedHashMap<DdlInstance, List<String>>();
        raw.put(instance("db2"), List.of("user_z2"));
        raw.put(instance("db1"), List.of("user_z1"));

        DdlPlan plan = DdlPlan.of(raw);

        assertEquals("实例按 host:port 升序", "db1:3306", plan.instances().get(0).displayName());
        assertEquals("db2:3306", plan.instances().get(1).displayName());
    }

    @Test
    public void emptyInputsProduceEmptyPlan() {
        assertTrue(DdlPlan.of(null).isEmpty());
        assertTrue(DdlPlan.of(Map.of()).isEmpty());
        assertTrue("实例存在但库列表为空 → 仍是空计划（不能算「处理了 1 个实例」）",
                DdlPlan.of(Map.of(instance("db1"), List.of())).isEmpty());
        assertTrue(DdlPlan.empty().isEmpty());
    }

    @Test
    public void describeNeverLeaksThePassword() {
        DdlPlan plan = DdlPlan.of(Map.of(instance("db1"), List.of("user_z1")));

        String text = String.join("\n", plan.describe());

        assertFalse("计划里不能出现口令", text.contains("pwd"));
        assertTrue(text.contains("db1:3306"));
        assertTrue(text.contains("user_z1"));
    }
}
