package com.zyd.game.base.util;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 集合判空的<b>唯一口径</b>：{@code null} 与空集合都算空。
 *
 * <p><b>为什么单独一个类</b>：{@code java.util.Collections} 没有 {@code isEmpty(Collection)}，
 * 每个调用点写 {@code x == null || x.isEmpty()} 会出现「有人漏判 null」的漂移。
 * 旧实现来自外部工具类（继承 commons-collections 的 {@code CollectionUtils}），本类只保留用到的两个重载。
 *
 * <p><b>并发</b>：纯静态函数，无状态。
 */
public final class Collects {

    private Collects() {
    }

    /** {@code null} 或空集合返回 {@code true}。 */
    public static boolean isEmpty(Collection<?> collection) {
        return collection == null || collection.isEmpty();
    }

    /** {@code null} 或空 Map 返回 {@code true}。 */
    public static boolean isEmpty(Map<?, ?> map) {
        return map == null || map.isEmpty();
    }

    public static boolean isNotEmpty(List<?> existing) {
        return !isEmpty(existing);
    }
}
