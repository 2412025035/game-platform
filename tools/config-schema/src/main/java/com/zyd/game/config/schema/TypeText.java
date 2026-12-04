package com.zyd.game.config.schema;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * <b>类型文法</b>：描述符里 {@code <Field type="...">} 那一段文字。
 *
 * <h2>文法（有限集合，未知即报错）</h2>
 * <pre>
 * int          int:&gt;N     int:&gt;=N     int:..N     int:A..B
 * decimal      bool        string       string:..N   date
 * enum(a,b,c)  ref(sheet)  ref(sheet)!
 * </pre>
 * 末尾 {@code ?} 表示可空（默认必填）。可空与否也可以由描述符的
 * {@code optional="true"} 表达 —— 两条路等价，后者更啰嗦但更好读。
 *
 * <h2>为什么上界写成 {@code ..N} 而不是 {@code <=N}</h2>
 * 类型文本出现在 XML 属性里，而 {@code <} 在 XML 属性中<b>非法</b>
 * （必须写成 {@code &lt;}）。作者写 {@code string:<=20} 会得到一条「元素类型必须由匹配的
 * 结束标记终止」的语法错，报错位置指向那一行，却完全看不出是小于号的问题 ——
 * 实测踩到过。改成 {@code ..N}（读作「最多 N」）之后，全部文法都能原样写进属性。
 *
 * <h2>为什么只有这一种文法</h2>
 * 描述符、报错信息、将来的 schema 文件三处都要描述「这个字段是什么」。
 * 各写一套就会出现「描述符里能写、报错里说不清」这类问题。所以只有一份文法，
 * {@link #parse} 与 {@link #format} 互为逆运算（有用例钉住）。
 *
 * <h2>为什么 {@code int:>0} 写回时变成 {@code int:>=1}</h2>
 * 内部只存「闭区间下界」。{@code >0} 与 {@code >=1} 对整数完全等价，
 * 统一成一种写法是为了让「同一份配置两次生成同样的文本」——否则 diff 里会出现
 * 「只是换了个写法」的噪音。
 *
 * <h2>并发</h2>
 * 无状态，静态方法可并发调用。
 */
public final class TypeText {

    /** 报错时列出的完整文法（只在出错时拼一次，不放进常量字符串免得与实现漂移）。 */
    private static final String SUPPORTED =
            "int / int:>N / int:>=N / int:..N / int:A..B / decimal / bool / "
                    + "string / string:..N / date / enum(a,b,c) / ref(表名) / ref(表名)!";

    /** 表名只允许这些字符：它要能出现在 ref(...) 里，且要能当文件名的一部分。 */
    private static final Pattern TABLE_NAME = Pattern.compile("[A-Za-z0-9_.]+");

    private TypeText() {
    }

    /**
     * 解析类型文本。
     *
     * @param text   描述符里 {@code type="..."} 的原文（可为 {@code null} 或空 → 报错）
     * @param name   字段名（产物键）
     * @param column 中文列名（用于报错定位）
     * @param key    是否主键
     * @return 分解后的字段声明（{@code defaultValue} 为 {@code null}，由调用方按 {@code default=} 补齐）
     * @throws IllegalArgumentException 文法不认识，或数值部分非法（消息里带原文与可用文法）
     */
    public static FieldSpec parse(String text, String name, String column, boolean key) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("type 不能为空；支持：" + SUPPORTED);
        }
        String s = text.trim();
        boolean required = true;
        if (s.endsWith("?")) {
            required = false;
            s = s.substring(0, s.length() - 1).trim();
            if (s.isEmpty()) {
                throw new IllegalArgumentException("type 不能只有 ?；支持：" + SUPPORTED);
            }
        }

        if (s.startsWith("ref(")) {
            return parseRef(s, name, column, key, required);
        }
        if (s.startsWith("enum(")) {
            return parseEnum(s, name, column, key, required);
        }
        if (s.equals("int")) {
            return intSpec(name, column, key, required, null, null);
        }
        if (s.startsWith("int:")) {
            return parseIntWithBounds(s, name, column, key, required);
        }
        if (s.equals("decimal")) {
            return simple(name, column, FieldSpec.FieldKind.DECIMAL, key, required);
        }
        if (s.equals("bool")) {
            return simple(name, column, FieldSpec.FieldKind.BOOL, key, required);
        }
        if (s.equals("date")) {
            return simple(name, column, FieldSpec.FieldKind.DATE, key, required);
        }
        if (s.equals("string")) {
            return new FieldSpec(name, column, FieldSpec.FieldKind.STRING, key, required,
                    null, null, null, Set.of(), null, false, null);
        }
        if (s.startsWith("string:")) {
            String bound = s.substring("string:".length()).trim();
            if (!bound.startsWith("..")) {
                throw new IllegalArgumentException(
                        "string 的长度只支持 string:..N（最多 N 个字符，实际「" + s + "」）");
            }
            int maxLength = parseIntInRange(bound.substring(2), "string 长度");
            if (maxLength < 1) {
                throw new IllegalArgumentException("string 的长度上限必须 >= 1（实际 " + maxLength + "）");
            }
            return new FieldSpec(name, column, FieldSpec.FieldKind.STRING, key, required,
                    null, null, maxLength, Set.of(), null, false, null);
        }
        throw new IllegalArgumentException("不认识的类型「" + s + "」；支持：" + SUPPORTED);
    }

    /**
     * 反向生成类型文本。
     *
     * <p>生成的文本再解析一次，必须得到<b>等价</b>的 {@link FieldSpec}
     * （{@code int:>0} 与 {@code int:>=1} 视为等价，见类注释）。
     */
    public static String format(FieldSpec field) {
        StringBuilder text = new StringBuilder();
        switch (field.kind()) {
            case INT:
                text.append("int");
                if (field.min() != null && field.max() != null) {
                    text.append(':').append(field.min()).append("..").append(field.max());
                } else if (field.min() != null) {
                    text.append(":>=").append(field.min());
                } else if (field.max() != null) {
                    text.append(":..").append(field.max());
                }
                break;
            case DECIMAL:
                text.append("decimal");
                break;
            case BOOL:
                text.append("bool");
                break;
            case STRING:
                text.append("string");
                if (field.maxLength() != null) {
                    text.append(":..").append(field.maxLength());
                }
                break;
            case ENUM:
                text.append("enum(").append(String.join(",", field.enumValues())).append(')');
                break;
            case DATE:
                text.append("date");
                break;
            case REF:
                text.append("ref(").append(field.refTarget()).append(')');
                if (field.refRequireAll()) {
                    text.append('!');
                }
                break;
            default:
                throw new IllegalStateException("未覆盖的类型：" + field.kind());
        }
        if (!field.required()) {
            text.append('?');
        }
        return text.toString();
    }

    private static FieldSpec parseRef(String s, String name, String column, boolean key, boolean required) {
        int close = s.indexOf(')');
        if (close < 0) {
            throw new IllegalArgumentException("ref 缺少右括号：「" + s + "」；写法是 ref(表名) 或 ref(表名)!");
        }
        String target = s.substring("ref(".length(), close).trim();
        if (target.isEmpty()) {
            throw new IllegalArgumentException("ref(...) 里的表名不能为空");
        }
        if (!TABLE_NAME.matcher(target).matches()) {
            throw new IllegalArgumentException(
                    "ref 的表名「" + target + "」只能由字母、数字、下划线、点组成");
        }
        String tail = s.substring(close + 1).trim();
        boolean requireAll = "!".equals(tail);
        if (!tail.isEmpty() && !requireAll) {
            throw new IllegalArgumentException(
                    "ref(...) 之后只允许写 !（表示父表每个主键都必须在子表出现）；实际「" + tail + "」");
        }
        return new FieldSpec(name, column, FieldSpec.FieldKind.REF, key, required,
                null, null, null, Set.of(), target, requireAll, null);
    }

    private static FieldSpec parseEnum(String s, String name, String column, boolean key, boolean required) {
        int close = s.lastIndexOf(')');
        if (close < 0) {
            throw new IllegalArgumentException("enum 缺少右括号：「" + s + "」；写法是 enum(a,b,c)");
        }
        if (close != s.length() - 1) {
            throw new IllegalArgumentException("enum(...) 之后不允许再有内容：「" + s + "」");
        }
        String inner = s.substring("enum(".length(), close).trim();
        if (inner.isEmpty()) {
            throw new IllegalArgumentException("enum(...) 里至少要有一个取值");
        }
        Set<String> values = new LinkedHashSet<>();
        for (String part : inner.split(",", -1)) {
            String value = part.trim();
            if (value.isEmpty()) {
                throw new IllegalArgumentException("enum(...) 里有空的取值（逗号重复？）：「" + s + "」");
            }
            if (!values.add(value)) {
                throw new IllegalArgumentException("enum(...) 里取值重复：「" + value + "」");
            }
        }
        return new FieldSpec(name, column, FieldSpec.FieldKind.ENUM, key, required,
                null, null, null, values, null, false, null);
    }

    private static FieldSpec parseIntWithBounds(String s, String name, String column, boolean key,
                                                boolean required) {
        String bound = s.substring("int:".length()).trim();
        if (bound.startsWith(">=")) {
            return intSpec(name, column, key, required, parseInt(bound.substring(2), "下界"), null);
        }
        if (bound.startsWith(">")) {
            long exclusive = parseInt(bound.substring(1), "下界");
            if (exclusive == Long.MAX_VALUE) {
                throw new IllegalArgumentException("int:>" + exclusive + " 没有可表示的整数上界");
            }
            return intSpec(name, column, key, required, exclusive + 1, null);
        }
        if (bound.startsWith("..")) {
            return intSpec(name, column, key, required, null, parseInt(bound.substring(2), "上界"));
        }
        int dots = bound.indexOf("..");
        if (dots > 0) {
            long low = parseInt(bound.substring(0, dots), "区间下界");
            long high = parseInt(bound.substring(dots + 2), "区间上界");
            if (low > high) {
                throw new IllegalArgumentException("区间下界 " + low + " 大于上界 " + high);
            }
            return intSpec(name, column, key, required, low, high);
        }
        throw new IllegalArgumentException("int 的范围只支持 int:>N / int:>=N / int:..N / int:A..B；实际「"
                + s + "」");
    }

    private static FieldSpec intSpec(String name, String column, boolean key, boolean required,
                                     Long min, Long max) {
        return new FieldSpec(name, column, FieldSpec.FieldKind.INT, key, required,
                min, max, null, Set.of(), null, false, null);
    }

    private static FieldSpec simple(String name, String column, FieldSpec.FieldKind kind,
                                    boolean key, boolean required) {
        return new FieldSpec(name, column, kind, key, required,
                null, null, null, Set.of(), null, false, null);
    }

    private static long parseInt(String text, String what) {
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(what + "不是整数：「" + text.trim() + "」");
        }
    }

    /** 解析成 int，并拒绝超出 int 范围的值（长度上限不可能有 20 亿那么大）。 */
    private static int parseIntInRange(String text, String what) {
        long value = parseInt(text, what);
        if (value > Integer.MAX_VALUE || value < Integer.MIN_VALUE) {
            throw new IllegalArgumentException(what + "超出 int 范围：" + value);
        }
        return (int) value;
    }
}
