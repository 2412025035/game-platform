package com.zyd.game.misc.writebehind;

import java.util.Map;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;

/**
 * <b>兜底文件的 JSONL 格式</b>：关服落盘（{@link FlushSpill}）与本地 outbox 共用一份口径。
 *
 * <p><b>为什么单独抽出来</b>：两份代码各建一个 {@code Gson} 时，最容易漂移的是
 * 「是否转义 HTML」与「数字解析成什么类型」—— 前者让中文在文件里变成 {@code \\uXXXX}（可读性全无），
 * 后者让 {@code Long} 读回成 {@code Double}（id 精度丢失）。所以只留一份。
 *
 * <p><b>格式约束</b>：值只允许 JDK 基本类型与它们的集合。业务类型必须先编码成
 * {@code Map<String, Object>}，公共层不认识它们。
 */
public final class SpillFormat {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private static final TypeToken<Map<String, Object>> MAP_TYPE = new TypeToken<Map<String, Object>>() {
    };

    private SpillFormat() {
    }

    /** 一行 JSON。 */
    public static String toJson(Object value) {
        return GSON.toJson(value);
    }

    /** 一行 JSON → map；不是 JSON 对象时抛。 */
    public static Map<String, Object> toMap(String json) {
        return GSON.fromJson(json, MAP_TYPE.getType());
    }

    /** 一行 JSON → 对象（要取 {@code t} 之类的字段时用）。 */
    public static JsonObject toObject(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }
}
