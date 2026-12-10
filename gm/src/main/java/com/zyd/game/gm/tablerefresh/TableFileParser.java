package com.zyd.game.gm.tablerefresh;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

/**
 * <b>读「导出后的表」</b>：把一份 {@code <表名>.json} 解析成「列名 + 若干行」。
 *
 * <h2>文件形态</h2>
 * 与内容表产物完全一致（同一个导出链路的产物）：
 * <pre>
 * [
 *   { "id": 2500000, "name": "测试材料", "stackLimit": 0 },
 *   { "id": 2500001, "name": "牧草",     "stackLimit": 0 }
 * ]
 * </pre>
 * 顶层必须是<b>数组</b>，每个元素是<b>对象</b>，键就是目标表的列名。
 *
 * <h2>为什么要求「每行的键集合一致」</h2>
 * 写入时列清单只算一次（批量 INSERT 用同一套占位符）。如果第 2 行少了某个键，
 * 那一列会静默变成 NULL 或默认值 —— 而这种错在数据上看不出来，只会在线上表现为
 * 「某个参数莫名变成默认值」。所以这里直接拒绝，并指出是<b>第几行缺哪个键</b>。
 *
 * <p><b>为什么不用 POI</b>：GM 收的是<b>导出产物</b>，不是 Excel。导出链路（Luban）
 * 已经把 Excel 变成了 JSON，GM 再解一次 Excel 等于把两条链路耦合起来，
 * 还会把 POI（约 15 MB）拖进管理端。
 *
 * <p><b>并发</b>：无可变状态，静态方法。
 */
public final class TableFileParser {

    /** 表名允许的形态：字母、数字、下划线，不以数字开头（普通 SQL 标识符）。 */
    private static final java.util.regex.Pattern IDENTIFIER =
            java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private TableFileParser() {
    }

    /**
     * 一张表的数据（列清单 + 行）。
     *
     * @param table   物理表名（= 文件名去掉扩展名）
     * @param columns 列清单（按文件里首次出现的顺序；写入时用它拼 INSERT）
     * @param rows    行；每行的键集合与 {@code columns} 一致
     */
    public record ParsedTable(String table, List<String> columns, List<Map<String, Object>> rows) {

        public ParsedTable {
            columns = List.copyOf(columns);
            rows = List.copyOf(rows);
        }

        /** 行数。 */
        public int rowCount() {
            return rows.size();
        }
    }

    /**
     * 文件名 → 物理表名。
     *
     * <p>约定（2026-12-10 定）：「导出时导出成英文文件，英文和数据库表名对应」，
     * 所以 {@code activity_a_param.json} 就是表 {@code activity_a_param}。
     * 大小写保持原样 —— MySQL 在 Linux 上表名区分大小写（{@code lower_case_table_names=0}），
     * 悄悄转小写会让「配置里写的表名」和「实际表名」对不上。
     *
     * <p>表名还必须是<b>普通 SQL 标识符</b>（字母、数字、下划线；不以数字开头）。
     * 这不是洁癖：表名会被拼进 {@code DELETE FROM <表>} 与 {@code INSERT INTO <表>}，
     * 白名单挡不住「白名单里刚好写了一个带反引号的字符串」这种情况。
     *
     * @param fileName 上传的文件名（可带路径）
     * @return 表名；文件名不合法时抛 {@link IllegalArgumentException}
     */
    public static String tableNameOf(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            throw new IllegalArgumentException("文件名不能为空");
        }
        String name = fileName.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        int dot = name.lastIndexOf('.');
        String stem = dot >= 0 ? name.substring(0, dot) : name;
        if (stem.isBlank()) {
            throw new IllegalArgumentException("文件名里取不出表名（只给了扩展名？）：" + fileName);
        }
        if (!IDENTIFIER.matcher(stem).matches()) {
            throw new IllegalArgumentException("表名不合法（只允许字母、数字、下划线，且不以数字开头）："
                    + stem + "（来自文件 " + fileName + "）");
        }
        return stem;
    }

    /**
     * 解析一份数据文件。
     *
     * @param table      物理表名（由 {@link #tableNameOf(String)} 得到）
     * @param sourceName 来源名，只用于错误消息
     * @param content    文件内容（UTF-8 文本）
     * @return 解析结果
     * @throws IllegalArgumentException 不是数组 / 不是对象 / 空文件 / 行间键不一致
     */
    public static ParsedTable parse(String table, String sourceName, String content) {
        String name = sourceName == null || sourceName.isBlank() ? table + ".json" : sourceName;
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException(name + " 是空文件（导出产物至少是一个空数组 []）");
        }
        JsonElement root;
        try {
            root = JsonParser.parseString(content);
        } catch (JsonSyntaxException e) {
            throw new IllegalArgumentException(name + " 不是合法 JSON：" + e.getMessage(), e);
        }
        if (!root.isJsonArray()) {
            throw new IllegalArgumentException(name
                    + " 的顶层必须是数组（每行一个对象），实际是 " + kindOf(root));
        }
        JsonArray array = root.getAsJsonArray();
        List<String> columns = new ArrayList<String>();
        Set<String> columnSet = new LinkedHashSet<String>();
        List<Map<String, Object>> rows = new ArrayList<Map<String, Object>>(array.size());
        for (int i = 0; i < array.size(); i++) {
            int lineNo = i + 1;
            JsonElement element = array.get(i);
            if (!element.isJsonObject()) {
                throw new IllegalArgumentException(name + " 第 " + lineNo + " 行不是对象，是 "
                        + kindOf(element) + "；每一行必须是「列名 → 值」的对象");
            }
            JsonObject object = element.getAsJsonObject();
            Map<String, Object> row = new java.util.LinkedHashMap<String, Object>();
            for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
                String column = entry.getKey();
                if (column.isBlank()) {
                    throw new IllegalArgumentException(name + " 第 " + lineNo + " 行有空列名");
                }
                row.put(column, valueOf(name, lineNo, column, entry.getValue()));
            }
            if (i == 0) {
                columnSet.addAll(row.keySet());
                columns.addAll(row.keySet());
            } else {
                Set<String> missing = new java.util.LinkedHashSet<String>(columnSet);
                missing.removeAll(row.keySet());
                if (!missing.isEmpty()) {
                    throw new IllegalArgumentException(name + " 第 " + lineNo
                            + " 行缺列 " + missing + "（每行的列必须一致，否则缺的列会静默变成默认值）");
                }
                Set<String> extra = new java.util.LinkedHashSet<String>(row.keySet());
                extra.removeAll(columnSet);
                if (!extra.isEmpty()) {
                    throw new IllegalArgumentException(name + " 第 " + lineNo
                            + " 行多出列 " + extra + "（与第 1 行的列不一致）");
                }
            }
            rows.add(row);
        }
        if (columns.isEmpty() && !rows.isEmpty()) {
            throw new IllegalArgumentException(name + " 第一行没有列（空对象无法推断目标表的列）");
        }
        // 空数组是合法输入：它表达的正是「这张表现在应该没有行」——
        // 服务端会只执行 DELETE（列无从推断，也不需要推断）。
        return new ParsedTable(table, columns, rows);
    }

    /**
     * JSON 标量 → Java 值。
     *
     * <p>数字保留为 {@link java.math.BigDecimal}（不转 double）：{@code 1000000000000000001}
     * 这样的 id 走 double 会丢精度，而运营参数里 id/金额都不小。
     * 布尔转 {@code 1/0}（MySQL 的 {@code TINYINT(1)} 惯例）。{@code null} 保留为 null
     * （写入时按「显式 NULL」，与「列没出现、走默认值」是两件事）。
     */
    private static Object valueOf(String source, int lineNo, String column, JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return null;
        }
        if (element.isJsonPrimitive()) {
            var primitive = element.getAsJsonPrimitive();
            if (primitive.isBoolean()) {
                return primitive.getAsBoolean() ? 1 : 0;
            }
            if (primitive.isNumber()) {
                return primitive.getAsBigDecimal();
            }
            return primitive.getAsString();
        }
        throw new IllegalArgumentException(source + " 第 " + lineNo + " 行列 " + column
                + " 是 " + kindOf(element) + "；只支持字符串/数字/布尔/null（嵌套结构请拆成多列）");
    }

    private static String kindOf(JsonElement element) {
        if (element == null || element.isJsonNull()) {
            return "null";
        }
        if (element.isJsonArray()) {
            return "数组";
        }
        if (element.isJsonObject()) {
            return "对象";
        }
        return "标量";
    }
}
