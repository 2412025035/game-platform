package com.zyd.game.misc.configparam;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * <b>把 base 与覆盖合并成生效值</b>：{@code 生效值 = override ?? base}。
 *
 * <p><b>定位</b>：纯函数，不碰数据库。{@link JdbcConfigParamStore} 只负责两条查询，
 * 合并规则全在这里 —— 这样「覆盖优先、到期失效、撤销失效、重复覆盖报错」这几条
 * 都能在没有库的机器上被用例覆盖（真库用例只补「列名与 SQL 对不对」）。
 *
 * <h2>四条规则（写错都不会报错，只会让线上值不对）</h2>
 * <ul>
 * <li><b>覆盖优先</b>：同一 {@code (表, 键)} 同时有 base 与生效覆盖时，取覆盖值。</li>
 * <li><b>到期即失效</b>：判据是 {@code expireAtMs > nowMs}，<b>不看</b>库里的 {@code IsActive}。
 * 清理任务可能没跑，按 {@code IsActive} 判定会把过期覆盖当成生效。</li>
 * <li><b>只有覆盖、没有 base 的键也保留</b>：GM 可以先给「导出还不知道」的键设覆盖。
 * 丢掉它会让 GM 的动作静默无效（GM 以为改了，线上没变）。这种行的 {@code baseValue} 是
 * {@code null}，与「base 是空串」区分。</li>
 * <li><b>同一键出现两条生效覆盖直接抛</b>：MySQL 5.7 没有部分索引，这条只能靠代码守。
 * 随便挑一条会让读取结果「看起来正常」，而实际上谁生效取决于行的顺序。</li>
 * </ul>
 *
 * <p><b>为什么排序输出</b>：结果按 {@code (表, 键)} 升序。GM 页面与日志要能对比两次快照，
 * 顺序不固定的话 diff 里全是噪声。
 *
 * <p><b>并发</b>：无可变状态，静态方法，可并发调用。
 */
public final class ConfigParamMerger {

    private ConfigParamMerger() {
    }

    /**
     * 合并 base 与覆盖。
     *
     * @param base       {@code config_param} 的行（同一环境）
     * @param overrides  {@code config_override} 的行；<b>调用方应只传 {@code IsActive = 1} 的行</b>，
     *                   本方法只再按到期时刻过滤一次（两个条件都要满足，理由见类注释）
     * @param nowMs      判定到期用的时刻（epoch 毫秒）；由调用方给，便于用例固定时间
     * @return 按 {@code (表, 键)} 升序的生效值列表
     * @throws IllegalStateException base 里同一键出现两次，或同一键有两条生效覆盖
     */
    public static List<ConfigParamValue> merge(
            List<ConfigParamBase> base,
            List<ConfigParamOverride> overrides,
            long nowMs) {

        Map<Key, ConfigParamBase> baseByKey = new LinkedHashMap<Key, ConfigParamBase>(base.size() * 2);
        for (ConfigParamBase row : base) {
            ConfigParamBase previous = baseByKey.put(new Key(row.table(), row.key()), row);
            if (previous != null) {
                // 主键 (Env, TableName, ParamKey) 保证了这不该发生；发生了说明读到的不是
                // 「一张表」而是被 UNION 拼接的结果，那种情况下「哪一行生效」没有答案。
                throw new IllegalStateException("base 里同一键出现了两次：" + row.table() + "." + row.key()
                        + "（值 " + previous.value() + " / " + row.value() + "）");
            }
        }

        Map<Key, ConfigParamOverride> activeOverrides =
                new LinkedHashMap<Key, ConfigParamOverride>(overrides.size() * 2);
        for (ConfigParamOverride override : overrides) {
            if (!override.isActiveAt(nowMs)) {
                continue;
            }
            Key key = new Key(override.table(), override.key());
            ConfigParamOverride clash = activeOverrides.put(key, override);
            if (clash != null) {
                throw new IllegalStateException("同一键有两条生效覆盖：" + override.table() + "." + override.key()
                        + "（操作员 " + clash.operator() + " 与 " + override.operator()
                        + "）；GM 写入路径应先撤销旧的，再用 db/schema/11-platform_config.schema.sql 末尾的校验 SQL 复查");
            }
        }

        // TreeMap 按 Key 的自然顺序（先表后键）输出，保证两次快照的 diff 只有真正的变化。
        Map<Key, ConfigParamValue> merged = new TreeMap<Key, ConfigParamValue>();
        for (Map.Entry<Key, ConfigParamBase> entry : baseByKey.entrySet()) {
            ConfigParamBase row = entry.getValue();
            merged.put(entry.getKey(), new ConfigParamValue(
                    row.table(), row.key(), row.value(), activeOverrides.get(entry.getKey())));
        }
        for (Map.Entry<Key, ConfigParamOverride> entry : activeOverrides.entrySet()) {
            if (merged.containsKey(entry.getKey())) {
                continue;
            }
            ConfigParamOverride override = entry.getValue();
            merged.put(entry.getKey(), new ConfigParamValue(
                    override.table(), override.key(), null, override));
        }
        return new ArrayList<ConfigParamValue>(merged.values());
    }

    /**
     * 合并用的唯一键：{@code (表, 键)} 两个字段，<b>不是</b>拼接后的字符串。
     *
     * <p>表名与键名都允许点号，所以 {@code "a.b" + "c"} 与 {@code "a" + "b.c"} 拼接后相同 ——
     * 用字符串当键会让两条不同的参数互相覆盖，而现象是「某个参数莫名取了别人的值」。
     */
    private record Key(String table, String key) implements Comparable<Key> {

        @Override
        public int compareTo(Key other) {
            int byTable = table.compareTo(other.table);
            return byTable != 0 ? byTable : key.compareTo(other.key);
        }
    }
}
