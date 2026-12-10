package com.zyd.game.gameserver.module.activity.config;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.zyd.game.misc.configparam.ConfigParamValue;

/**
 * <b>运营参数的一份不可变快照</b>：{@code (表, 键) → 生效值}，带类型化读取。
 *
 * <h2>为什么单独一个类型，而不是直接暴露 {@code ConfigParamStore}</h2>
 * 业务代码要的是「这个开关开没开」，不是「去库查两条 SQL」。快照把「读库」与「读值」分开：
 * 读库由 {@link GameParamCache} 按周期做，读值是纯内存操作，可以在热路径上调用。
 *
 * <h2>取值语义（三条，别改）</h2>
 * <ul>
 * <li><b>键不存在 → 用调用方给的默认值</b>：默认值是「这个功能原本的行为」，
 * 所以没配参数时进程行为与加参数之前<b>完全一致</b>（升级不会因为少配一个键而变）。</li>
 * <li><b>键存在但类型不对 → 抛</b>：{@link #intValue} 遇到 {@code "abc"} 抛
 * {@link IllegalStateException}，消息带 {@code 表.键=实际值}。静默退回默认值会让
 * 「配了但没生效」变成一场猜谜，而那正是运营参数最容易踩的坑。</li>
 * <li><b>值一律按字符串存</b>：库里是 {@code TEXT}，类型由读取方解释（与 {@code config_param} 的口径一致）。</li>
 * </ul>
 *
 * <h2>消费建议</h2>
 * 读一次、用在一次决策上，不要每帧每包都读（虽然它是纯内存，但每次都查 Map 会让
 * 「这个值什么时候变的」变得不可追踪）。需要「改了就立刻生效」的地方，在
 * {@link GameParamCache#reload()} 之后重新取一次快照。
 *
 * <p><b>并发</b>：不可变，可跨线程共享。
 */
public final class GameParams {

    private static final GameParams EMPTY = new GameParams(Map.of(), 0L);

    private final Map<String, String> values;

    private final long loadedAtMs;

    private GameParams(Map<String, String> values, long loadedAtMs) {
        this.values = values;
        this.loadedAtMs = loadedAtMs;
    }

    /** 空快照（还没加载过）。 */
    public static GameParams empty() {
        return EMPTY;
    }

    /**
     * 由读取侧的结果构造快照。
     *
     * @param loaded 读取侧的生效值（已合并 base 与覆盖）
     * @param loadedAtMs 加载时刻（epoch 毫秒），只用于状态上报
     * @return 快照
     */
    public static GameParams of(List<ConfigParamValue> loaded, long loadedAtMs) {
        Map<String, String> values = new LinkedHashMap<String, String>(loaded.size() * 2);
        for (ConfigParamValue value : loaded) {
            values.put(keyOf(value.table(), value.key()), value.effectiveValue());
        }
        return new GameParams(Collections.unmodifiableMap(values), loadedAtMs);
    }

    /** 快照里的键数。 */
    public int size() {
        return values.size();
    }

    /** 加载时刻（epoch 毫秒）；空快照是 0。 */
    public long loadedAtMs() {
        return loadedAtMs;
    }

    /**
     * 取原始字符串。
     *
     * @return 键不存在时为空
     */
    public Optional<String> text(String table, String key) {
        return Optional.ofNullable(values.get(keyOf(table, key)));
    }

    /** 取字符串，缺省用 {@code defaultValue}。 */
    public String textOrDefault(String table, String key, String defaultValue) {
        return values.getOrDefault(keyOf(table, key), defaultValue);
    }

    /**
     * 取整数。
     *
     * @param defaultValue 键不存在时的值（应当等于「没有这个参数」时的行为）
     * @throws IllegalStateException 键存在但不是整数
     */
    public int intValue(String table, String key, int defaultValue) {
        String raw = values.get(keyOf(table, key));
        if (raw == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            throw badValue(table, key, raw, "整数");
        }
    }

    /**
     * 取长整数。
     *
     * @throws IllegalStateException 键存在但不是整数
     */
    public long longValue(String table, String key, long defaultValue) {
        String raw = values.get(keyOf(table, key));
        if (raw == null) {
            return defaultValue;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw badValue(table, key, raw, "长整数");
        }
    }

    /**
     * 取布尔。
     *
     * <p>接受 {@code true/false} 与 {@code 1/0}（大小写不敏感），其余一律抛 ——
     * 运营在 Excel/页面里写 {@code 是}/{@code yes}/{@code 开} 都是可能的，
     * 静默当成 false 会让「开关打开了但没生效」查很久。
     *
     * @throws IllegalStateException 键存在但不是布尔
     */
    public boolean boolValue(String table, String key, boolean defaultValue) {
        String raw = values.get(keyOf(table, key));
        if (raw == null) {
            return defaultValue;
        }
        String normalized = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (normalized.equals("true") || normalized.equals("1")) {
            return true;
        }
        if (normalized.equals("false") || normalized.equals("0")) {
            return false;
        }
        throw badValue(table, key, raw, "布尔（true/false 或 1/0）");
    }

    /**
     * 所有键（{@code 表.键}，按插入顺序），用于状态上报与排查。
     *
     * <p><b>返回 List 而不是 Set</b>：表名与键名都允许点号，{@code a.b + c} 与 {@code a + b.c}
     * 拼出来是同一个字符串，用 Set 会静默少一条。内部查值用的是 {@code \u0000} 分隔的键，
     * 不受这个歧义影响 —— 这个方法只用于显示。
     *
     * @return 不可变列表
     */
    public java.util.List<String> keys() {
        java.util.List<String> display = new java.util.ArrayList<String>(values.size());
        for (String key : values.keySet()) {
            int split = key.indexOf('\u0000');
            display.add(key.substring(0, split) + "." + key.substring(split + 1));
        }
        return java.util.Collections.unmodifiableList(display);
    }

    private static IllegalStateException badValue(String table, String key, String raw, String expected) {
        return new IllegalStateException("运营参数 " + table + "." + key + "=" + raw
                + " 不是" + expected + "（改这个值的人在 config_override 里留了操作员与原因，先找他确认）");
    }

    /**
     * 拼 Map 的键。
     *
     * <p>表名与键名都允许点号，所以这里用 {@code \u0000} 作分隔符 —— 它不可能出现在
     * 表名/键名里（{@code config_param} 的写入侧校验过形态），而 {@code "."} 会撞。
     */
    private static String keyOf(String table, String key) {
        return table + '\u0000' + key;
    }
}
