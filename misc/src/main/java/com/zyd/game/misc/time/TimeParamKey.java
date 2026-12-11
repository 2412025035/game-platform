package com.zyd.game.misc.time;

import java.util.Date;
import java.util.Objects;

/**
 * <b>时间参数键</b>：表达式求值（{@code ITime_*} 系列）在计算"现在处于哪个时间段"时，需要调用方提供
 * 几个上下文时间点（开服时间、注册时间）。本类就是这些时间点的<b>类型化键</b>。
 *
 * <p><b>为什么是"带泛型的键对象"而不是字符串键</b>：{@link TimeParam} 里混存 {@link Date} 与其它类型，
 * 用字符串键时取值必须强转，写错类型只会在运行期炸在很远的地方；泛型键把"这个键对应 {@link Date}"
 * 变成编译期事实。
 *
 * <p><b>相等性按 {@code keyName} 比较，不是按实例</b>：外部的 {@code ITime_*} 实现里
 * {@code param.get(TimeParamKey.OPEN_TIME)} 用的是 {@code equals}。所以两个 {@code keyName} 相同的键
 * 必须互相命中 —— 若改成按实例比较，"用自己 new 的键去读"会永远读不到，而那种缺陷不报错。
 *
 * <p><b>{@code keyName} 是跨实现的约定，不要改</b>：{@code "OpTime"} / {@code "userRegisterTime"}
 * 与外部的 {@code misc.timev2} 逐字一致。理由：本类目前还会被外部的 {@code ITime_*} 读到
 * （见 {@code game-platform/mainserver} 的 {@code User} / {@code Zone} / {@code ZoneUnit}），
 * 而它们按 {@code keyName} 查找。改一个字符的表现是"时间条件永远算成不满足"，没有异常。
 * 等 {@code ITime_*} 也换成自有实现之后，这里才能自由改名。
 *
 * <p><b>并发</b>：不可变（只有 {@code final keyName}），可被任意线程共享。
 *
 * @param <V> 该键对应的值类型
 */
public final class TimeParamKey<V> {

    /** 开服时间（区服 / 合服单元）。 */
    public static final TimeParamKey<Date> OPEN_TIME = new TimeParamKey<Date>("OpTime");

    /** 用户注册时间。 */
    public static final TimeParamKey<Date> USER_REGISTER_TIME = new TimeParamKey<Date>("userRegisterTime");

    private final String keyName;

    public TimeParamKey(String keyName) {
        this.keyName = Objects.requireNonNull(keyName, "keyName");
    }

    /**
     * 取出值时把 {@code Object} 转成 {@code V}。
     *
     * <p>不做运行期类型检查：{@link TimeParam#put} 的签名已经保证了写进去的是 {@code V}，
     * 再加一层 {@code isInstance} 只会掩盖"同一个 keyName 被两个不同 {@code V} 的键共用"这种用法错误
     * （那种错误应当在设计期避免，而不是在每次读时付一次判断）。
     */
    @SuppressWarnings("unchecked")
    V castValue(Object value) {
        return (V) value;
    }

    public String keyName() {
        return keyName;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (other == null || getClass() != other.getClass()) {
            return false;
        }
        TimeParamKey<?> that = (TimeParamKey<?>) other;
        return keyName.equals(that.keyName);
    }

    @Override
    public int hashCode() {
        return keyName.hashCode();
    }

    @Override
    public String toString() {
        return "TimeParamKey{" + keyName + '}';
    }
}
