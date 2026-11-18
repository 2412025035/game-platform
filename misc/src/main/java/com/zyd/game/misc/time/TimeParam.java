package com.zyd.game.misc.time;

import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * <b>时间参数表</b>：{@link TimeParamKey} → 值（目前都是 {@link java.util.Date}）。
 *
 * <p><b>定位</b>：这是表达式求值的<b>输入</b>。求值方（{@code ITime_*} 系列）需要知道"开服时间""注册时间"
 * 才能把"开服第 3 天""每天 20:00"这类配置换算成具体区间；这些值不属于时间表达式本身，
 * 所以由调用方通过本类传进去。
 *
 * <p><b>为什么不是 {@code Map<String, Object>}</b>：见 {@link TimeParamKey} 的说明（类型化键）。
 *
 * <p><b>{@link #EMPTY_PARAM} 是只读的</b>：它用 {@link Collections#emptyMap()} 承载，
 * 所以对它 {@code put} 会抛 {@link UnsupportedOperationException}。这是有意的 ——
 * 它是给"没有上下文可提供"的场景做共享常量用的；如果允许写，第一个写它的人会把值泄漏给所有人
 * （进程级共享对象），而这种"串味"没有任何日志。
 *
 * <p><b>并发</b>：本类<b>不是</b>线程安全的。它按"构造 → 填充 → 交给求值方"的一次性用法设计
 * （{@code exportTimeParam} 的调用形态）；需要跨线程共享时请各自构造，不要共享同一个实例。
 * 外部的实现同样是这个约定，所以这里没有加锁 —— 加锁会让"每个用户每次求值"都多一次同步。
 */
public final class TimeParam {

    /** 空参数（只读）。给"没有上下文"的场景共享，<b>不要往它里面 put</b>。 */
    public static final TimeParam EMPTY_PARAM = new TimeParam(Collections.<TimeParamKey<?>, Object>emptyMap());

    private static final int DEFAULT_INITIAL_CAPACITY = 2;

    private final Map<TimeParamKey<?>, Object> values;

    public TimeParam() {
        this(DEFAULT_INITIAL_CAPACITY, false);
    }

    /**
     * @param ordered {@code true} 时按写入顺序迭代（诊断输出与用例断言需要稳定顺序时用）
     */
    public TimeParam(boolean ordered) {
        this(DEFAULT_INITIAL_CAPACITY, ordered);
    }

    public TimeParam(int initialCapacity) {
        this(initialCapacity, false);
    }

    public TimeParam(int initialCapacity, boolean ordered) {
        if (initialCapacity < 0) {
            throw new IllegalArgumentException("<TimeParam> initialCapacity 不能为负，实际 " + initialCapacity);
        }
        this.values = ordered
                ? new LinkedHashMap<TimeParamKey<?>, Object>(initialCapacity)
                : new HashMap<TimeParamKey<?>, Object>(initialCapacity);
    }

    private TimeParam(Map<TimeParamKey<?>, Object> values) {
        this.values = values;
    }

    /** 取值；键不存在时返回 {@code null}（<b>不抛</b>：调用方常需要"没有就按默认口径算"）。 */
    public <V> V get(TimeParamKey<V> key) {
        Object value = values.get(key);
        return value == null ? null : key.castValue(value);
    }

    /** 写值；返回写入的值（便于链式写法）。 */
    public <V> V put(TimeParamKey<V> key, V value) {
        values.put(key, value);
        return value;
    }

    public boolean containsKey(TimeParamKey<?> key) {
        return values.containsKey(key);
    }

    /** 只读视图；给"要遍历所有参数"的求值方用。 */
    public Set<Map.Entry<TimeParamKey<?>, Object>> entrySet() {
        return Collections.unmodifiableSet(values.entrySet());
    }

    /** 参数个数（诊断用；{@link #EMPTY_PARAM} 为 0）。 */
    public int size() {
        return values.size();
    }
}
