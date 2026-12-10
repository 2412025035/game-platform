package com.zyd.game.config.params;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>运营参数快照文件（{@code params.jsonl}）的解析与判重</b>。
 *
 * <h2>为什么这个类在 {@code config-tables} 而不在某个工具里</h2>
 * 同一份格式有三个使用方：导表工具（Excel 到快照）、发布工具（快照到增量 SQL）、
 * GM（读线上环境里的快照一键发布）。前两个在离线工具里，第三个在 GM 进程里，
 * 而 GM 不可能依赖离线工具（那会把 POI 拖进管理端）—— 共用代码只能放在
 * 「两边都依赖、且不依赖存储/通信」的模块里，{@code config-tables} 正是这一层
 * （只依赖 gson）。
 *
 * <h2>格式</h2>
 * 一行一个 JSON 对象，空行忽略，字段必须是<b>字符串</b>：
 * <pre>
 * {"table":"activity","key":"openCost","value":"200"}
 * </pre>
 * 值只接受字符串（{@code "200"}），不接受裸数字（{@code 200}）：后者会让
 * {@code 1000} 与 {@code 1e3} 这类写法悄悄变成同一个值，读起来分不清是谁写的。
 *
 * <h2>错误消息为什么一定带行号</h2>
 * 这份文件是人（或另一个工具）写的，最常见的错是「少一个字段」与「数字没加引号」。
 * 几百行的文件里没有行号，定位一次要几分钟；带上行号之后，报错本身就指明了改哪一行。
 *
 * <p><b>并发</b>：无可变状态，静态方法可并发调用。
 */
public final class ParamsSnapshot {

    private ParamsSnapshot() {
    }

    /**
     * 读一份快照文件。
     *
     * @param file 文件路径
     * @return 参数行（按文件顺序，可能含重复键）
     * @throws IOException 读失败、文件不是普通文件、或格式不合法（消息带文件名与行号）
     */
    public static List<ParamEntry> read(Path file) throws IOException {
        if (file == null) {
            throw new IOException("快照文件路径不能为空");
        }
        if (!Files.isRegularFile(file)) {
            throw new IOException("文件不存在或不是普通文件：" + file);
        }
        return parse(file.toString(), Files.readString(file, StandardCharsets.UTF_8));
    }

    /**
     * 解析一段快照内容（GM 的上传路径用它：内容已经在内存里，没有磁盘文件）。
     *
     * @param source  来源名，只用于错误消息（文件名或「上传的 file 字段」）
     * @param content 内容（UTF-8 文本）
     * @return 参数行（按文件顺序）
     * @throws IOException 格式不合法（消息带 {@code source} 与行号）
     */
    public static List<ParamEntry> parse(String source, String content) throws IOException {
        if (content == null) {
            throw new IOException((source == null ? "快照" : source) + " 内容为空");
        }
        String name = source == null || source.isBlank() ? "params.jsonl" : source;
        String[] lines = content.split("\\R", -1);
        List<ParamEntry> rows = new ArrayList<ParamEntry>(lines.length);
        for (int i = 0; i < lines.length; i++) {
            int lineNo = i + 1;
            String line = lines[i];
            if (line.isBlank()) {
                continue;
            }
            JsonObject object = objectOf(name, lineNo, line);
            rows.add(new ParamEntry(
                    stringOf(name, lineNo, object, "table"),
                    stringOf(name, lineNo, object, "key"),
                    stringOf(name, lineNo, object, "value")));
        }
        return rows;
    }

    /**
     * 按 {@code (表, 键)} 排序并判重。
     *
     * <p><b>为什么必须判重而不是「后一个覆盖前一个」</b>：同一份文件里出现两条同键行，
     * 说明有人手工合并过两份导出；按顺序取后者会让「同一份文件导出两次的结果不同」，
     * 而发布报告里的行数也会与实际不一致。这类错误应当当场失败。
     *
     * <p>判重按 {@code (table, key)} 两个字段比，不用 {@code table + "." + key} 拼串 ——
     * 两个名字都允许点号，拼串会漏判。
     *
     * @param rows 解析出来的行（可含重复）
     * @return 按 {@code (表, 键)} 升序、无重复的行
     * @throws IllegalArgumentException 同一键出现两次
     */
    public static List<ParamEntry> uniqueSorted(List<ParamEntry> rows) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        Map<String, ParamEntry> seen = new HashMap<String, ParamEntry>(rows.size() * 2);
        List<ParamEntry> sorted = new ArrayList<ParamEntry>(rows);
        sorted.sort(Comparator.comparing(ParamEntry::table).thenComparing(ParamEntry::key));
        for (ParamEntry row : sorted) {
            String key = row.table() + '\u0000' + row.key();
            ParamEntry duplicate = seen.put(key, row);
            if (duplicate != null) {
                throw new IllegalArgumentException(
                        "参数快照里同一键出现了两次：" + row.id() + "（值 " + duplicate.value() + " / "
                                + row.value() + "）；「后一个覆盖前一个」会让同一份文件导出两次结果不同");
            }
        }
        return List.copyOf(sorted);
    }

    private static JsonObject objectOf(String source, int lineNo, String line) throws IOException {
        try {
            JsonElement element = JsonParser.parseString(line);
            if (!element.isJsonObject()) {
                throw new IOException(source + " 第 " + lineNo + " 行不是 JSON 对象：" + line);
            }
            return element.getAsJsonObject();
        } catch (JsonSyntaxException e) {
            throw new IOException(source + " 第 " + lineNo + " 行不是合法 JSON：" + line, e);
        }
    }

    private static String stringOf(String source, int lineNo, JsonObject object, String name)
            throws IOException {
        JsonElement element = object.get(name);
        if (element == null || element.isJsonNull()) {
            throw new IOException(source + " 第 " + lineNo + " 行缺字段 " + name + "：" + object);
        }
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IOException(source + " 第 " + lineNo + " 行字段 " + name
                    + " 必须是字符串（数字请加引号）：" + object);
        }
        return element.getAsString();
    }
}
