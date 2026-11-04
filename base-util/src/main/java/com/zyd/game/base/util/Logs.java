package com.zyd.game.base.util;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * <b>结构化日志的公共入口</b>：构造字段、校验事件名、格式化成一行的规范文本。
 *
 * <p><b>定位</b>：本类只做「把一条日志变成稳定的形状」，<b>不输出</b>（输出在 {@link LogSink} 的实现里）。
 * 这样同一份字段既能给日志框架，也能给测试断言，还能给监控大板 —— 三处不会各写一套拼接。
 *
 * <p><b>格式（大板按这个解析）</b>：{@code event=<事件名> <键>=<值> <键>=<值> …}
 * <ul>
 *   <li>键按插入顺序输出（{@link #fields(Object...)} 返回 {@link LinkedHashMap}）；</li>
 *   <li>值含空格、引号或控制字符时用双引号包裹，内部 {@code "} 与 {@code \} 转义；</li>
 *   <li>{@code null} 记成字面量 {@code null}（<b>不丢弃</b> —— 丢字段会让看板以为「这条日志没有这个维度」）。</li>
 * </ul>
 *
 * <p><b>为什么校验事件名</b>：事件名是看板的聚合键。允许随手写（{@code WarzoneTick} / {@code warzone_tick} /
 * {@code warzone-tick}）就等于没有聚合键 —— 三处写法会让同一条曲线断成三条。所以强制小写点分
 * （{@code warzone.tick.alerts}），改名会立刻在用例里炸，而不是在看板上静默丢数据。
 *
 * <p><b>并发</b>：全部静态方法、无共享状态。
 */
public final class Logs {

    /** 小写点分：{@code warzone.tick} / {@code db.pool.timeout}。 */
    private static final Pattern EVENT = Pattern.compile("[a-z][a-z0-9]*(\\.[a-z0-9]+)*");

    /** 字段名：驼峰或小写下划线都允许，但不能带空格/点（那会破坏 {@code k=v} 的解析）。 */
    private static final Pattern FIELD = Pattern.compile("[A-Za-z][A-Za-z0-9_]*");

    private static final Map<String, Object> EMPTY = Map.of();

    private Logs() {
    }

    /**
     * 构造字段表（{@code 键, 值, 键, 值, …}）。
     *
     * @throws IllegalArgumentException 参数个数为奇数、键不是字符串、或键不符合 {@link #FIELD}
     */
    public static Map<String, Object> fields(Object... keyValues) {
        if (keyValues == null || keyValues.length == 0) {
            return EMPTY;
        }
        if (keyValues.length % 2 != 0) {
            throw new IllegalArgumentException("字段必须成对出现（键, 值）：实际 " + keyValues.length + " 个参数");
        }
        Map<String, Object> fields = new LinkedHashMap<>(keyValues.length / 2);
        for (int i = 0; i < keyValues.length; i += 2) {
            Object key = keyValues[i];
            if (!(key instanceof String name)) {
                throw new IllegalArgumentException("字段名必须是字符串：第 " + i + " 个参数是 "
                        + (key == null ? "null" : key.getClass().getSimpleName()));
            }
            checkField(name);
            fields.put(name, keyValues[i + 1]);
        }
        return Collections.unmodifiableMap(fields);
    }

    /**
     * 校验并返回事件名（原样返回，便于链式调用）。
     *
     * @throws IllegalArgumentException 不符合小写点分格式
     */
    public static String checkEvent(String event) {
        Objects.requireNonNull(event, "event");
        if (!EVENT.matcher(event).matches()) {
            throw new IllegalArgumentException("事件名必须是「小写 + 点分」（例如 warzone.tick）：实际「" + event
                    + "」。事件名是监控大板的聚合键，随手写的写法会让同一条曲线断成几条");
        }
        return event;
    }

    /**
     * 把一条日志格式化成规范文本（不含级别 —— 级别由输出侧决定怎么体现）。
     *
     * @throws IllegalArgumentException 事件名或字段名不符合格式
     */
    public static String format(String event, Map<String, Object> fields) {
        checkEvent(event);
        StringBuilder text = new StringBuilder(64).append("event=").append(event);
        if (fields != null) {
            for (Map.Entry<String, Object> entry : fields.entrySet()) {
                checkField(entry.getKey());
                text.append(' ').append(entry.getKey()).append('=').append(value(entry.getValue()));
            }
        }
        return text.toString();
    }

    private static void checkField(String name) {
        if (!FIELD.matcher(name).matches()) {
            throw new IllegalArgumentException("字段名只能用字母/数字/下划线且以字母开头（例如 alertCount）：实际「"
                    + name + "」。带空格或点会破坏 k=v 的解析");
        }
    }

    /** 值需要加引号就加引号并转义；其余原样输出，保证数字/布尔在文本里也是可解析的。 */
    private static String value(Object raw) {
        if (raw == null) {
            return "null";
        }
        String text = String.valueOf(raw);
        if (text.isEmpty()) {
            return "\"\"";
        }
        boolean needsQuote = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c <= ' ' || c == '"' || c == '\\' || c == '=') {
                needsQuote = true;
                break;
            }
        }
        if (!needsQuote) {
            return text;
        }
        StringBuilder escaped = new StringBuilder(text.length() + 8).append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') {
                escaped.append('\\');
            }
            escaped.append(c);
        }
        return escaped.append('"').toString();
    }
}
