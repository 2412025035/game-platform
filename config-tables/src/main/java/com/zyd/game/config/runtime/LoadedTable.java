package com.zyd.game.config.runtime;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>一张表的加载结果</b>：行列表 + 按主键的索引。
 *
 * <p><b>为什么加载期就把索引建好</b>：读取侧最常见的用法是「按 id 查一行」。
 * 如果每次查都遍历列表，一张 1460 行的表在热路径上就是 O(n)；而索引只建一次。
 * 这正是「读取易」那条优先级（docs/reference/config-strategy.md §1.1）的具体落地。
 *
 * <p><b>为什么主键是字符串</b>：产物里主键是数字，但复合主键要拼接；
 * 统一成字符串让单列与复合主键用同一套索引。
 *
 * <p><b>为什么放在 config-tables 而不是 misc</b>：它是「配置表」的形状，
 * 只被配置装载与物品定义使用；放在公共领域层会让 GM / 跨服也看到一串它用不到的配置类型。
 *
 * <p><b>并发</b>：不可变，可跨线程共享。
 *
 * @param tableName 产物名（逻辑表名）
 * @param rows      行（按产物里的顺序，即主键升序）
 * @param byKey     主键串 → 行
 * @param <T>       行类型
 */
public record LoadedTable<T>(String tableName, List<T> rows, Map<String, T> byKey) {

    public LoadedTable {
        rows = List.copyOf(rows);
        byKey = Collections.unmodifiableMap(new LinkedHashMap<>(byKey));
    }

    /** 行数。 */
    public int size() {
        return rows.size();
    }

    /**
     * 按主键查一行。
     *
     * @param key 主键串（单列主键就是该列的字符串形式）
     * @return 行；不存在返回 {@code null}
     */
    public T get(String key) {
        return byKey.get(key);
    }
}
