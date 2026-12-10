package com.zyd.game.gameserver.db.conf;

import java.util.Arrays;
import java.util.Iterator;
import java.util.NoSuchElementException;

/**
 * 一组「范围」值（例如 {@code 亚洲/中国/广东/广州}）：<b>元素为 {@code null} 表示通配 {@code %} </b>。
 *
 * <p><b>定位</b>：{@link ScopedConf} 的查找键。资源库配置的优先级规则完全由「从最具体到最宽」
 * 与「从最宽到最具体」这两种遍历顺序表达，本类就是那两种顺序的实现。
 *
 * <p><b>为什么尾部 {@code null} 要被裁掉</b>：{@code %/%} 与 {@code %} 表示同一件事（都没限定）。
 * 不裁的话同一个范围会有多个键，配置就会「有时命中、有时不命中」，而且完全看不出原因。
 *
 * <p><b>顺序语义</b>（调用方必须知道自己要哪一种）：
 * <ul>
 *   <li>{@link #max2self()}：从最宽到自身 —— 用于「先铺默认值，再用更具体的覆盖」；</li>
 *   <li>{@link #self2max()}：从自身到最宽 —— 用于「找到第一个非空就返回」。</li>
 * </ul>
 *
 * <p><b>并发</b>：不可变；可安全共享。
 */
final class Scopes<T> {

    private final T[] values;

    @SuppressWarnings("unchecked")
    Scopes(T[] values) {
        if (values == null) {
            values = (T[]) new Object[0];
        }
        int breakIndex = values.length;
        for (int i = values.length - 1; i >= 0; i--) {
            if (values[i] != null) {
                break;
            }
            breakIndex = i;
        }
        if (breakIndex <= values.length - 1) {
            values = Arrays.copyOf(values, breakIndex);
        }
        this.values = values;
    }

    /** 位图：第 i 位为 1 表示第 i 个元素非 {@code null}。 */
    private int getIntValue() {
        int value = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i] != null) {
                value |= 1 << (values.length - i - 1);
            }
        }
        return value;
    }

    private static <T> T[] toArrayByIntValue(T[] values, int value) {
        T[] newValues = Arrays.copyOf(values, values.length);
        for (int i = 0; i < values.length; i++) {
            if (((1 << (values.length - i - 1)) & value) != 0) {
                newValues[i] = values[i];
            } else {
                newValues[i] = null;
            }
        }
        return newValues;
    }

    /**
     * 从最大范围逐渐缩小到自身范围（含）。
     *
     * <p>举例：{@code %/%/%} → {@code 亚洲/中国/%} → {@code 亚洲/中国/广东}。
     */
    Iterable<Scopes<T>> max2self() {
        return () -> new Iterator<Scopes<T>>() {
            private final T[] originalValues = values;
            private final int endValue = getIntValue();
            private int curValue = 0;

            @Override
            public boolean hasNext() {
                return curValue <= endValue;
            }

            @Override
            public Scopes<T> next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                Scopes<T> newScopes = new Scopes<T>(toArrayByIntValue(originalValues, curValue));
                curValue++;
                return newScopes;
            }
        };
    }

    /**
     * 从自身范围（含）逐渐扩大到最大范围。
     *
     * <p>举例：{@code 亚洲/中国/广东} → {@code 亚洲/中国/%} → {@code %/%/%}。
     */
    Iterable<Scopes<T>> self2max() {
        return () -> new Iterator<Scopes<T>>() {
            private final T[] originalValues = values;
            private final int endValue = 0;
            private int curValue = getIntValue();

            @Override
            public boolean hasNext() {
                return curValue >= endValue;
            }

            @Override
            public Scopes<T> next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                Scopes<T> newScopes = new Scopes<T>(toArrayByIntValue(originalValues, curValue));
                curValue--;
                return newScopes;
            }
        };
    }

    @Override
    public int hashCode() {
        final int prime = 31;
        int result = 1;
        result = prime * result + Arrays.hashCode(values);
        return result;
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (obj == null || getClass() != obj.getClass()) {
            return false;
        }
        Scopes<?> other = (Scopes<?>) obj;
        return Arrays.equals(values, other.values);
    }

    @Override
    public String toString() {
        return Arrays.toString(values);
    }
}
