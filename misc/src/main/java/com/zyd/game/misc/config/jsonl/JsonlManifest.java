package com.zyd.game.misc.config.jsonl;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>产物清单</b>（{@code manifest.jsonl}）的读取与校验：确认「这份产物就是导表工具生成的那一份」。
 *
 * <h2>为什么用清单而不是在启动期重验每条记录</h2>
 * 产物是生成物，导出期已经按描述符校验过（类型 / 必填 / 枚举 / 未声明的键）。
 * 启动期唯一还需要回答的问题是：<b>这个文件还是不是当初生成的那一个</b> ——
 * 被手改过、被别的版本工具覆盖过、拷贝时截断过。一次 sha256 就能回答，
 * 而「逐条重验类型」回答的是另一个问题（而且每行都要跑一遍）。
 *
 * <h2>清单格式</h2>
 * 一行一张表（写侧 {@code ManifestWriter} 的格式）：
 * <pre>{@code {"format":1,"table":"currency","file":"currency.jsonl","rows":188,"sha256":"…"}}</pre>
 *
 * <p>清单缺失、没有这张表、{@code format} 不认识、hash 不符 —— 一律<b>启动失败</b>。
 * 这几种情况的共同点是「部署不完整或产物被改过」，继续跑只会让错误出现在更晚的地方。
 *
 * <p><b>并发</b>：无状态。
 */
public final class JsonlManifest {

    /** 清单文件名（与写侧一致）。 */
    public static final String FILE_NAME = "manifest.jsonl";

    /** 支持的格式版本；写侧 {@code ManifestWriter.FORMAT} 加一时这里必须同步。 */
    public static final int SUPPORTED_FORMAT = 1;

    private JsonlManifest() {
    }

    /**
     * 一条产物记录。
     *
     * @param table  产物名
     * @param file   文件名
     * @param rows   记录条数（写侧写入的；本类不据此校验，sha256 已经覆盖内容）
     * @param sha256 文件内容的 sha256（小写十六进制）
     */
    public record Entry(String table, String file, int rows, String sha256) {
    }

    /**
     * 读清单。
     *
     * @param manifestFile 清单文件
     * @return 产物名 → 记录（按文件里的顺序）
     * @throws IOException              文件读不了
     * @throws IllegalStateException    格式不对（缺字段 / format 不认识 / 表名重复）
     */
    public static Map<String, Entry> read(Path manifestFile) throws IOException {
        List<String> lines = Files.readAllLines(manifestFile, StandardCharsets.UTF_8);
        Map<String, Entry> entries = new LinkedHashMap<>();
        int lineNo = 0;
        for (String line : lines) {
            lineNo++;
            if (line.isBlank()) {
                continue;
            }
            Entry entry = parseEntry(manifestFile, lineNo, line);
            if (entries.putIfAbsent(entry.table(), entry) != null) {
                throw new IllegalStateException("清单「" + manifestFile + "」第 " + lineNo
                        + " 行：表「" + entry.table() + "」重复。同一张表出现两条记录时，"
                        + "不知道哪一条才是这次生成的，不能猜");
            }
        }
        return entries;
    }

    /**
     * 校验某个产物与清单一致。
     *
     * @param directory 产物目录（清单与产物在同一个目录）
     * @param table     产物名
     * @throws IOException           文件读不了
     * @throws IllegalStateException 清单缺失、没有这张表、产物缺失、或 sha256 不符
     */
    public static void verify(Path directory, String table) throws IOException {
        Path manifestFile = directory.resolve(FILE_NAME);
        if (!Files.isRegularFile(manifestFile)) {
            throw new IllegalStateException("产物清单缺失：" + manifestFile.toAbsolutePath()
                    + "。清单记录每张产物的 sha256，缺了就无法判断产物是否完整 ——"
                    + " 导表工具会把清单和产物一起写到同一个目录，部署时不要只拷 .jsonl");
        }
        Map<String, Entry> entries = read(manifestFile);
        Entry entry = entries.get(table);
        if (entry == null) {
            throw new IllegalStateException("产物清单「" + manifestFile.toAbsolutePath()
                    + "」里没有表「" + table + "」；清单里有：" + entries.keySet()
                    + "。要么部署漏了这张表，要么表名写错了");
        }
        Path artifact = directory.resolve(entry.file());
        if (!Files.isRegularFile(artifact)) {
            throw new IllegalStateException("清单登记了「" + entry.file() + "」，但文件不存在："
                    + artifact.toAbsolutePath() + "。清单与产物必须一起部署");
        }
        String actual = sha256(Files.readAllBytes(artifact));
        if (!actual.equalsIgnoreCase(entry.sha256())) {
            throw new IllegalStateException("产物「" + artifact.toAbsolutePath() + "」的 sha256 与清单不符："
                    + "清单=" + entry.sha256() + "，实际=" + actual
                    + "。说明文件在导出之后被改过或被别的版本覆盖过 ——"
                    + " 不要用「改一个字试试」的方式处理，重新导一次");
        }
    }

    private static Entry parseEntry(Path manifestFile, int lineNo, String line) {
        JsonElement element;
        try {
            element = JsonParser.parseString(line);
        } catch (JsonParseException e) {
            throw new IllegalStateException("清单「" + manifestFile + "」第 " + lineNo
                    + " 行不是合法 JSON：" + e.getMessage(), e);
        }
        if (!element.isJsonObject()) {
            throw new IllegalStateException("清单「" + manifestFile + "」第 " + lineNo
                    + " 行不是 JSON 对象（清单约定是一行一条记录）");
        }
        JsonObject json = element.getAsJsonObject();
        int format = intField(manifestFile, lineNo, json, "format");
        if (format != SUPPORTED_FORMAT) {
            throw new IllegalStateException("清单「" + manifestFile + "」第 " + lineNo + " 行的 format="
                    + format + "，本程序只认识 " + SUPPORTED_FORMAT
                    + "。格式版本变了说明产物结构变了，要换对应版本的服务器，不能按旧规则读");
        }
        return new Entry(
                stringField(manifestFile, lineNo, json, "table"),
                stringField(manifestFile, lineNo, json, "file"),
                intField(manifestFile, lineNo, json, "rows"),
                stringField(manifestFile, lineNo, json, "sha256"));
    }

    private static String stringField(Path manifestFile, int lineNo, JsonObject json, String name) {
        JsonElement element = json.get(name);
        if (element == null || element.isJsonNull() || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isString()) {
            throw new IllegalStateException("清单「" + manifestFile + "」第 " + lineNo
                    + " 行缺少字符串字段「" + name + "」");
        }
        return element.getAsString();
    }

    private static int intField(Path manifestFile, int lineNo, JsonObject json, String name) {
        JsonElement element = json.get(name);
        if (element == null || element.isJsonNull() || !element.isJsonPrimitive()
                || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalStateException("清单「" + manifestFile + "」第 " + lineNo
                    + " 行缺少整数字段「" + name + "」");
        }
        try {
            return element.getAsInt();
        } catch (NumberFormatException e) {
            throw new IllegalStateException("清单「" + manifestFile + "」第 " + lineNo
                    + " 行的「" + name + "」不是整数：" + element, e);
        }
    }

    /** 计算 sha256（小写十六进制）；与写侧 {@code ManifestWriter.sha256} 同一算法。 */
    public static String sha256(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 不提供 SHA-256", e);
        }
    }
}
