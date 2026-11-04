package com.zyd.game.actor.pool.internal;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * <b>观测开关的判据</b>（{@link ActorObservation#resolveEnabled(String)}）：只认字面量 {@code true}。
 *
 * <h2>我为什么补这条</h2>
 * 观测面（额度 peak / denied、邮箱回收统计）是"额度该配多大"的唯一依据。而它有一个很容易
 * 被写错、且写错之后<b>没有任何报错</b>的地方 —— 开关的解析：
 * 若写成"只要不是 false 就算开"，那么 {@code -Dcom.zyd.game.actor.pool.observe=0} 会被当成"开"，
 * 于是有人在生产上写 {@code =0} 想关掉，实际开着、还多了热路径开销；
 * 反过来若写成"必须等于 1"，那么按文档写 {@code =true} 的人会得到"关"，
 * 现象是"读数全是 0"，而 0 又会被读成"没忙过"。
 * <p>
 * 所以这条用例钉的是<b>一个精确的契约</b>：{@code true}（忽略大小写与首尾空白）才开，其余一律关。
 *
 * <h2>敏感性验证（1:1）</h2>
 * 把 {@code resolveEnabled} 改成 {@code rawPropertyValue != null}（"给了就算开"）→
 * {@link #anythingOtherThanTrueMeansOff()} 里 5 条断言全部失败；改成 {@code "1".equals(...)} →
 * {@link #trueInAnyCaseEnablesIt()} 失败。
 */
public class ActorObservationTest {

    /** 只有 {@code true}（忽略大小写、允许首尾空白）才开启。 */
    @Test
    public void trueInAnyCaseEnablesIt() {
        assertTrue(ActorObservation.resolveEnabled("true"));
        assertTrue("大小写不应影响判据（-D 的值由人敲，不该逼人记大小写）",
                ActorObservation.resolveEnabled("TRUE"));
        assertTrue(ActorObservation.resolveEnabled("TrUe"));
        assertTrue("首尾空白应当被容忍（启动脚本里拼参数很容易带空格）",
                ActorObservation.resolveEnabled(" true "));
    }

    /**
     * 其余一切取值都是<b>关</b>，包括"看起来像真"的 {@code 1} / {@code on} / {@code yes}。
     * <p>
     * 我特意把 {@code 0} 单列一条断言：它是"想关掉观测"最自然的写法，
     * 而宽松解析会让它变成"开" —— 这类"反直觉的生效"是最难发现的配置缺陷。
     */
    @Test
    public void anythingOtherThanTrueMeansOff() {
        assertFalse("未配置必须是关（生产默认语义）", ActorObservation.resolveEnabled((String) null));
        assertFalse(ActorObservation.resolveEnabled(""));
        assertFalse(ActorObservation.resolveEnabled("   "));
        assertFalse("0 是「想关掉」的自然写法，绝不能变成开", ActorObservation.resolveEnabled("0"));
        assertFalse(ActorObservation.resolveEnabled("false"));
        assertFalse("1 不是 true（不要为了「顺手」把开关做成宽松解析）",
                ActorObservation.resolveEnabled("1"));
        assertFalse(ActorObservation.resolveEnabled("on"));
        assertFalse(ActorObservation.resolveEnabled("yes"));
    }

    /**
     * 属性名是<b>对外契约</b>：启动脚本、压测工具（{@code RunOwnEngineBaseline} 在 main 第一行
     * {@code System.setProperty}）都按它写。改字段值等于让"我开了观测"静默失效。
     * <p>
     * <b>2026-10-27</b>：旧前缀的兜底名已删除（不再做静默兼容）。这条断言只钉一个名字 ——
     * 将来再改它，必须连着启动脚本与文档一起改。
     */
    @Test
    public void propertyNamesAreFrozenRuntimeContracts() {
        assertEquals("com.zyd.game.actor.pool.observe", ActorObservation.ENABLED_PROPERTY);
    }

    /**
     * 显式值优先：主名出现（哪怕是空串）就以它为准，没有"兜底名"可以覆盖它。
     */
    @Test
    public void explicitValueDecidesRegardlessOfOtherProperties() {
        java.util.Map<String, String> properties = new java.util.HashMap<String, String>();

        properties.clear();
        properties.put(ActorObservation.ENABLED_PROPERTY, "true");
        assertTrue("显式 true = 开", ActorObservation.resolveEnabled(properties::get));

        properties.clear();
        properties.put(ActorObservation.ENABLED_PROPERTY, "false");
        assertFalse("显式 false = 关", ActorObservation.resolveEnabled(properties::get));

        properties.clear();
        properties.put(ActorObservation.ENABLED_PROPERTY, "");
        assertFalse("空串 = 关（白名单语义）", ActorObservation.resolveEnabled(properties::get));

        properties.clear();
        assertFalse("没配 = 关", ActorObservation.resolveEnabled(properties::get));
    }
}