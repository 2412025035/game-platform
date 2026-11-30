package com.zyd.game.config.export;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * <b>读运营参数的两份快照文件</b>：{@code params.jsonl} 与 {@code overrides.jsonl}。
 *
 * <p><b>定位</b>：写侧的输入适配层。{@link ParamPublishPlanner} 是纯函数，本类只负责
 * 「文件 → 值对象」，所以用例可以完全绕开磁盘（快照文件是运维/工具产出的，不该在
 * 单元测试里现造）。
 *
 * <h2>为什么是「快照文件」而不是连库</h2>
 * 导出工具不持有生产库凭据（{@code config-strategy.md} §10：SQL 本身就是评审物）。
 * 上一次 base 与当前 GM 覆盖各由一处产出，交给本工具读。
 *
 * <h2>格式</h2>
 * 一行一个 JSON 对象，空行忽略：
 * <pre>
 * params.jsonl     {"table":"activity","key":"openCost","value":"200"}
 * overrides.jsonl  {"table":"activity","key":"openCost","value":"180",
 *                   "operator":"张三","reason":"活动预热","expireAtMs":1764400000000}
 * </pre>
 *
 * <p><b>为什么错误消息一定带行号</b>：这两份文件是人（或另一个工具）写的，出错时最常见的是
 * 「少一个字段」或「数字写成了字符串」。没有行号，几百行的文件里定位一次要几分钟；
 * 而带上行号之后，报错本身就指明了要改哪一行。
 *
 * <p><b>并发</b>：无可变状态。
 */
public final class ParamSnapshots {

    private ParamSnapshots() {
    }

    /**
     * 读参数快照。
     *
     * @param file 文件路径
     * @return 参数行（按文件顺序）
     * @throws IOException 读失败
     */
    public static List<ParamRow> readParams(Path file) throws IOException {
        List<ParamRow> rows = new ArrayList<>();
        int lineNo = 0;
        for (String line : readLines(file)) {
            lineNo++;
            if (line.isBlank()) {
                continue;
            }
            JsonObject object = objectOf(file, lineNo, line);
            rows.add(new ParamRow(
                    stringOf(file, lineNo, object, "table"),
                    stringOf(file, lineNo, object, "key"),
                    stringOf(file, lineNo, object, "value")));
        }
        return rows;
    }

    /**
     * 读覆盖快照。
     *
     * @param file 文件路径
     * @return 覆盖项（按文件顺序）
     * @throws IOException 读失败
     */
    public static List<ParamOverride> readOverrides(Path file) throws IOException {
        List<ParamOverride> rows = new ArrayList<>();
        int lineNo = 0;
        for (String line : readLines(file)) {
            lineNo++;
            if (line.isBlank()) {
                continue;
            }
            JsonObject object = objectOf(file, lineNo, line);
            rows.add(new ParamOverride(
                    stringOf(file, lineNo, object, "table"),
                    stringOf(file, lineNo, object, "key"),
                    stringOf(file, lineNo, object, "value"),
                    stringOf(file, lineNo, object, "operator"),
                    object.has("reason") && !object.get("reason").isJsonNull()
                            ? object.get("reason").getAsString()
                            : "",
                    longOf(file, lineNo, object, "expireAtMs")));
        }
        return rows;
    }

    private static List<String> readLines(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("文件不存在或不是普通文件：" + file);
        }
        return Files.readAllLines(file, StandardCharsets.UTF_8);
    }

    private static JsonObject objectOf(Path file, int lineNo, String line) throws IOException {
        try {
            JsonElement element = JsonParser.parseString(line);
            if (!element.isJsonObject()) {
                throw new IOException(file + " 第 " + lineNo + " 行不是 JSON 对象：" + line);
            }
            return element.getAsJsonObject();
        } catch (JsonSyntaxException e) {
            throw new IOException(file + " 第 " + lineNo + " 行不是合法 JSON：" + line, e);
        }
    }

    private static String stringOf(Path file, int lineNo, JsonObject object, String name) throws IOException {
        JsonElement element = object.get(name);
        if (element == null || element.isJsonNull()) {
            throw new IOException(file + " 第 " + lineNo + " 行缺字段 " + name + "：" + object);
        }
        // 只接受字符串：值可能是 "200" 也可能被人写成 200，后者在 config_param 里同样是字符串，
        // 但接受数字会让「1000」与「1e3」这类写法悄悄变成同一个值，读起来分不清是谁写的。
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) {
            throw new IOException(file + " 第 " + lineNo + " 行字段 " + name
                    + " 必须是字符串（数字请加引号）：" + object);
        }
        return element.getAsString();
    }

    private static long longOf(Path file, int lineNo, JsonObject object, String name) throws IOException {
        JsonElement element = object.get(name);
        if (element == null || element.isJsonNull() || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isNumber()) {
            throw new IOException(file + " 第 " + lineNo + " 行字段 " + name
                    + " 必须是数字（epoch 毫秒）：" + object);
        }
        return element.getAsLong();
    }
}
