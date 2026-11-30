package com.zyd.game.misc.config.jsonl;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.zyd.game.config.schema.ConfigProblem;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>读一张 JSONL 配置表</b>：逐行解析、调用消费方的转换（<b>读取即校验</b>）、按主键建索引。
 *
 * <h2>它做什么、不做什么</h2>
 * <ul>
 *   <li><b>做</b>：JSON 语法、一行必须是对象、调用 {@link JsonlTable#fromJson}、
 *       按 {@link JsonlTable#keyOf} 检查主键唯一、把失败汇总成一次报告。</li>
 *   <li><b>不做</b>：类型 / 必填 / 枚举 / 有没有多余键 —— 这些由 {@code fromJson} 决定。
 *       它读什么字段就是在校验什么；它不读的键，多一个少一个都不影响服务运行。</li>
 * </ul>
 *
 * <h2>为什么校验必须和读取在同一趟</h2>
 * 分两趟意味着两套遍历逻辑，而报错会丢掉「读取时才知道的上下文」（比如某个字段是从哪一行
 * 的哪个键解析出来的）。同一趟还有一个好处：{@code fromJson} 里写的检查，
 * 天然就是「业务需要」的那几条 —— 没人会为了校验而校验，因为不读的字段根本写不出来。
 *
 * <h2>失败语义</h2>
 * 遍历完全部行再抛 {@link ConfigLoadException}，带上<b>全部</b>问题（配置错误往往成批出现，
 * 一次报全才不用改一条重启一次）。单行问题带上文件 / 表名 / 行号 / 列 / 值 / 期望。
 * 不允许「跳过坏行继续跑」—— 那会让某个物品悄悄没有上限，而日志里一切正常。
 *
 * <h2>为什么不校验「有没有多余键」</h2>
 * 那是配置管理问题（产物被手改、或由旧版本工具生成），用写侧 {@code manifest.jsonl} 的 sha256
 * 比对即可（见 {@link JsonlManifest}）。在读侧逐键检查的代价是「产物多了一个字段」变成
 * 服务起不来，而它对业务没有任何影响。
 *
 * <p><b>并发</b>：无状态，可并发读多张表。
 */
public final class JsonlReader {

    private JsonlReader() {
    }

    /**
     * 读一张表。
     *
     * @param file  产物文件；文件名必须是 {@code <tableName>.jsonl}（放错文件是装配错误，
     *              不是数据问题，所以直接抛 {@link IllegalArgumentException}）
     * @param table 读取契约（转换 + 业务校验 + 主键）
     * @param <T>   行类型
     * @return 加载结果（行 + 主键索引）
     * @throws IOException          文件读不了
     * @throws ConfigLoadException  内容不合格（带全部问题）
     */
    public static <T> LoadedTable<T> read(Path file, JsonlTable<T> table) throws IOException {
        String expectedName = table.tableName() + ".jsonl";
        String fileName = file.getFileName() == null ? file.toString() : file.getFileName().toString();
        if (!expectedName.equals(fileName)) {
            throw new IllegalArgumentException("产物文件名「" + fileName + "」与表名「"
                    + table.tableName() + "」不一致：期望 " + expectedName
                    + "。读错文件时数据会全部对不上，而字段名又恰好相同，所以在这里直接拒绝");
        }

        List<ConfigProblem> problems = new ArrayList<>();
        List<T> rows = new ArrayList<>();
        Map<String, T> byKey = new LinkedHashMap<>();

        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            int lineNo = 0;
            while ((line = reader.readLine()) != null) {
                lineNo++;
                if (line.isBlank()) {
                    continue;
                }
                JsonObject json = parse(fileName, table.tableName(), lineNo, line, problems);
                if (json == null) {
                    continue;
                }

                T value;
                try {
                    value = table.fromJson(json);
                } catch (ConfigRowException e) {
                    problems.add(new ConfigProblem(fileName, table.tableName(), lineNo,
                            e.column(), e.value(), e.getMessage()));
                    continue;
                } catch (RuntimeException e) {
                    // 业务代码里没包装的失败（NPE / NumberFormatException）也要带行号，
                    // 否则「第 137 行少了个字段」会变成一句与位置无关的崩溃。
                    // 值取这一行的原文（截断）：定位时能一眼认出是哪条记录。
                    problems.add(new ConfigProblem(fileName, table.tableName(), lineNo, "", abbreviate(line),
                            "把这一行转成对象失败：" + e));
                    continue;
                }

                String key = table.keyOf(value);
                if (key != null) {
                    if (byKey.containsKey(key)) {
                        problems.add(new ConfigProblem(fileName, table.tableName(), lineNo,
                                "主键", key,
                                "主键重复：与前面的行相同。重复行会让「按 id 查」取到其中任意一条，"
                                        + "谁生效取决于读取顺序"));
                        continue;
                    }
                    byKey.put(key, value);
                }
                rows.add(value);
            }
        }

        if (!problems.isEmpty()) {
            List<ConfigProblem> sorted = ConfigProblem.sorted(problems);
            throw new ConfigLoadException("配置表「" + table.tableName() + "」读取失败："
                    + sorted.size() + " 处问题，第一条是 " + sorted.get(0).format(), sorted);
        }
        return new LoadedTable<>(table.tableName(), rows, byKey);
    }

    private static JsonObject parse(String fileName, String tableName, int lineNo, String line,
                                    List<ConfigProblem> problems) {
        try {
            JsonElement element = JsonParser.parseString(line);
            if (!element.isJsonObject()) {
                problems.add(new ConfigProblem(fileName, tableName, lineNo, "", null,
                        "这一行不是 JSON 对象（产物约定是「一行一条记录」）"));
                return null;
            }
            return element.getAsJsonObject();
        } catch (JsonParseException e) {
            problems.add(new ConfigProblem(fileName, tableName, lineNo, "", null,
                    "JSON 语法错误：" + e.getMessage()));
            return null;
        }
    }

    /** 报错里的值只留前 120 字符：一行有 43 列时整行贴进消息会盖住真正的原因。 */
    private static String abbreviate(String text) {
        if (text == null || text.length() <= 120) {
            return text;
        }
        return text.substring(0, 120) + "…";
    }
}
