package com.zyd.game.misc.time;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.Test;

/**
 * {@link TimeParam} / {@link TimeParamKey} 的语义（纯逻辑，不需要库、不需要外部构件）。
 *
 * <h2>为什么值得单独测</h2>
 * 这几条都是"静默算错"的入口：
 * <ul>
 *   <li>键按 {@code keyName} 相等 —— 改成按实例相等后，"用自己 new 的键去读"永远读不到，
 *       时间条件会静默算成"不满足"；</li>
 *   <li>{@link TimeParam#EMPTY_PARAM} 必须只读 —— 它是进程级共享对象，能写就会把值泄漏给所有人；</li>
 *   <li>缺键返回 {@code null} 而不是抛 —— 调用方依赖这一点按默认口径计算。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link TimeParamKey#equals} 改成 {@code this == other} →
 * {@link #keysWithTheSameNameAreEqual()} 与 {@link #putThenGetWithADifferentKeyInstance()} 同时红。
 */
public class TimeParamTest {

    @Test
    public void getReturnsNullForAbsentKey() {
        TimeParam param = new TimeParam();
        assertNull("缺键返回 null（不抛）", param.get(TimeParamKey.OPEN_TIME));
        assertFalse(param.containsKey(TimeParamKey.OPEN_TIME));
        assertEquals(0, param.size());
    }

    @Test
    public void putThenGetRoundTripsTheValue() {
        TimeParam param = new TimeParam();
        Date openTime = new Date(1_700_000_000_000L);

        assertSame("put 返回写入的值", openTime, param.put(TimeParamKey.OPEN_TIME, openTime));
        assertSame(openTime, param.get(TimeParamKey.OPEN_TIME));
        assertTrue(param.containsKey(TimeParamKey.OPEN_TIME));
        assertEquals(1, param.size());

        Date registerTime = new Date(1_710_000_000_000L);
        param.put(TimeParamKey.USER_REGISTER_TIME, registerTime);
        assertEquals("两个键互不覆盖", 2, param.size());
        assertSame(registerTime, param.get(TimeParamKey.USER_REGISTER_TIME));
    }

    @Test
    public void putThenGetWithADifferentKeyInstance() {
        TimeParam param = new TimeParam();
        Date openTime = new Date(1_700_000_000_000L);
        param.put(TimeParamKey.OPEN_TIME, openTime);

        // 同一个 keyName 的另一实例必须命中：外部的 ITime_* 实现就是这样读的。
        TimeParamKey<Date> sameName = new TimeParamKey<Date>("OpTime");
        assertEquals("相等性按 keyName，不按实例", TimeParamKey.OPEN_TIME, sameName);
        assertSame("用另一个实例也要读得到", openTime, param.get(sameName));
    }

    @Test
    public void keysWithTheSameNameAreEqual() {
        TimeParamKey<Date> a = new TimeParamKey<Date>("OpTime");
        TimeParamKey<Date> b = new TimeParamKey<Date>("OpTime");
        TimeParamKey<Date> c = new TimeParamKey<Date>("userRegisterTime");

        assertEquals(a, b);
        assertEquals("hashCode 也要一致，否则放进 HashMap 会变成两个键", a.hashCode(), b.hashCode());
        assertNotEquals(a, c);
        assertNotEquals("不同 keyName 不能相等", a, TimeParamKey.USER_REGISTER_TIME);
        assertTrue("toString 带 keyName，排障时能直接看", a.toString().contains("OpTime"));
        assertEquals("OpTime", TimeParamKey.OPEN_TIME.keyName());
        assertEquals("userRegisterTime", TimeParamKey.USER_REGISTER_TIME.keyName());
    }

    @Test
    public void emptyParamIsReadOnlyAndEmpty() {
        assertNull(TimeParam.EMPTY_PARAM.get(TimeParamKey.OPEN_TIME));
        assertEquals(0, TimeParam.EMPTY_PARAM.size());
        try {
            TimeParam.EMPTY_PARAM.put(TimeParamKey.OPEN_TIME, new Date());
            fail("EMPTY_PARAM 是进程级共享常量，必须只读 —— 能写就会把值泄漏给所有使用者");
        } catch (UnsupportedOperationException expected) {
            // 预期
        }
    }

    @Test
    public void orderedConstructorKeepsInsertionOrder() {
        TimeParam ordered = new TimeParam(true);
        ordered.put(TimeParamKey.USER_REGISTER_TIME, new Date(2L));
        ordered.put(TimeParamKey.OPEN_TIME, new Date(1L));

        List<String> order = new ArrayList<String>();
        for (Map.Entry<TimeParamKey<?>, Object> entry : ordered.entrySet()) {
            order.add(entry.getKey().keyName());
        }
        assertEquals("ordered=true 时按写入顺序迭代（诊断输出要稳定）",
                List.of("userRegisterTime", "OpTime"), order);
    }

    @Test
    public void entrySetIsReadOnly() {
        TimeParam param = new TimeParam();
        param.put(TimeParamKey.OPEN_TIME, new Date());
        try {
            param.entrySet().clear();
            fail("entrySet 必须是只读视图：能改就等于求值方可以篡改输入");
        } catch (UnsupportedOperationException expected) {
            // 预期
        }
        assertEquals(1, param.size());
    }

    @Test
    public void negativeCapacityIsRejected() {
        try {
            new TimeParam(-1);
            fail("负容量必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("initialCapacity"));
        }
    }
}
