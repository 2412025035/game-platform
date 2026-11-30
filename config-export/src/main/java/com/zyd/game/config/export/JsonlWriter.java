package com.zyd.game.config.export;

import com.zyd.game.config.schema.FieldSpec;
import com.zyd.game.config.schema.SheetSchema;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * <b>把一张表写成 JSONL</b>：一行一条记录，规则见 docs/config-strategy.md §12.1.1。
 *
 * <h2>12 条产物规范里，这个类负责的几条</h2>
 * <ul>
 *   <li><b>键顺序</b>：固定为描述符里的声明顺序（不是 Excel 的列顺序）—— 声明顺序是契约，
 *       列顺序会被人拖动；</li>
 *   <li><b>排序</b>：按主键<b>数值</b>升序（复合主键逐级比较）。字符串序会把 {@code 10} 排在
 *       {@code 9} 前面，而人看的是数值序；</li>
 *   <li><b>空值省略</b>：没有值的键<b>不写</b>，绝不写 {@code null}。
 *       有 {@code default} 的字段先取默认值再判断；</li>
 *   <li><b>类型</b>：整数不带小数点、小数用 {@code toPlainString()}（避免 {@code 1.0E7}）、
 *       布尔写 {@code true/false}、其余按字符串转义；</li>
 *   <li><b>确定性</b>：同一份输入两次渲染必须逐字节相同 —— 这是 diff 与 hash 校验的前提。</li>
 * </ul>
 *
 * <h2>为什么空值省略而不是写 null</h2>
 * 「缺失 / 空串 / null」三态在配置里没有实际用途，而旧 XML 产物里 1453 / 1458 行带着
 * 字面量字符串 {@code "null"}，正是三态没收敛的产物。省略之后只有一种状态：<b>键不存在 = 没配</b>。
 *
 * <h2>调用前提</h2>
 * 必须先通过 {@link SheetValidator} 与 {@link CrossSheetValidator}：本类不做校验，
 * 遇到无法解析的值直接抛异常（而不是猜一个默认值）。
 *
 * <p><b>并发</b>：无状态，静态方法可并发调用。
 */
public final class JsonlWriter {

    private JsonlWriter() {
    }

    /**
     * 渲染成若干行（每行一条记录，按主键排序，不含行尾换行符）。
     *
     * @param schema 已绑定的 schema
     * @param grid   原始网格
     * @return 记录行（调用方负责加换行与落盘）
     */
    public static List<String> render(SheetSchema schema, SheetGrid grid) {
        List<Row> rows = new ArrayList<>(SheetValidator.scan(schema, grid).rows());
        rows.sort(keyComparator(schema));

        List<String> lines = new ArrayList<>(rows.size());
        for (Row row : rows) {
            lines.add(toJson(schema, row));
        }
        return lines;
    }

    /**
     * 写成一个文件。
     *
     * @param file   目标文件（约定命名为 {@code <表名>.jsonl}）
     * @param schema schema
     * @param grid   网格
     * @return 写入的字节数
     * @throws IOException 写不了
     */
    public static long write(Path file, SheetSchema schema, SheetGrid grid) throws IOException {
        byte[] bytes = toBytes(render(schema, grid));
        Path parent = file.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(file, bytes);
        return bytes.length;
    }

    /**
     * 把记录行拼成文件内容：UTF-8、LF、末尾恰好一个换行。
     *
     * <p><b>为什么不用 {@code System.lineSeparator()}</b>：在 Windows 上会写成 CRLF，
     * 于是同一份配置在两台机器上产出不同的字节，hash 校验与 diff 全部失效。
     */
    public static byte[] toBytes(List<String> lines) {
        if (lines.isEmpty()) {
            return new byte[0];
        }
        String text = String.join("\n", lines) + "\n";
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** 一条记录的 JSON：键按声明顺序，空值省略。 */
    private static String toJson(SheetSchema schema, Row row) {
        StringBuilder json = new StringBuilder("{");
        boolean first = true;
        for (FieldSpec field : schema.fields()) {
            String value = jsonValue(field, row.value(field.name()), row.excelRow());
            if (value == null) {
                continue;
            }
            if (!first) {
                json.append(',');
            }
            first = false;
            json.append('"').append(escape(field.name())).append("\":").append(value);
        }
        return json.append('}').toString();
    }

    /** 值的 JSON 字面量；返回 {@code null} 表示「省略这个键」。 */
    private static String jsonValue(FieldSpec field, String raw, int excelRow) {
        String value = raw == null ? null : raw.trim();
        if (value == null || value.isEmpty()) {
            String fallback = field.defaultValue();
            if (fallback == null) {
                return null;
            }
            value = fallback.trim();
            if (value.isEmpty()) {
                return null;
            }
        }
        try {
            switch (field.kind()) {
                case INT:
                    return Long.toString(Long.parseLong(value));
                case DECIMAL: {
                    BigDecimal decimal = new BigDecimal(value);
                    return decimal.signum() == 0 ? "0" : decimal.stripTrailingZeros().toPlainString();
                }
                case BOOL:
                    return Boolean.parseBoolean(value) ? "true" : "false";
                default:
                    return quote(value);
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("第 " + excelRow + " 行「" + field.displayName()
                    + "」的值「" + value + "」无法按 " + field.kind() + " 输出；"
                    + "写产物前必须先通过校验", e);
        }
    }

    private static String quote(String value) {
        return '"' + escape(value) + '"';
    }

    /** 标准 JSON 转义；非 ASCII 原样保留（否则中文全变成 \\uXXXX，评审时读不了）。 */
    private static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    out.append("\\\"");
                    break;
                case '\\':
                    out.append("\\\\");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                case '\b':
                    out.append("\\b");
                    break;
                case '\f':
                    out.append("\\f");
                    break;
                default:
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                    break;
            }
        }
        return out.toString();
    }

    /**
     * 主键比较：逐级比较，能当整数就按数值比，否则按字符串比。
     *
     * <p>为什么允许「能当整数就按数值比」而不是统一按字符串：主键绝大多数是 id，
     * 字符串序会把 {@code 10} 排到 {@code 9} 前面，而人看的是数值序。
     */
    private static Comparator<Row> keyComparator(SheetSchema schema) {
        return (left, right) -> {
            for (FieldSpec field : schema.keyFields()) {
                String a = trimToEmpty(left.value(field.name()));
                String b = trimToEmpty(right.value(field.name()));
                int compared = compareValues(a, b);
                if (compared != 0) {
                    return compared;
                }
            }
            return Integer.compare(left.excelRow(), right.excelRow());
        };
    }

    private static int compareValues(String a, String b) {
        Long left = tryParseLong(a);
        Long right = tryParseLong(b);
        if (left != null && right != null) {
            return Long.compare(left, right);
        }
        return a.compareTo(b);
    }

    private static Long tryParseLong(String value) {
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
