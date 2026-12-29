package com.zyd.game.config.runtime;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * <b>产物清单</b>：{@code manifest.jsonl} 的读写与校验。
 *
 * <h2>它拦的是什么</h2>
 * 它拦的不是「策划改错了数据」（那是导出期校验的事），而是
 * <b>「线上跑的这一份产物不是我以为的那一份」</b> —— 例如发布包被别的版本覆盖过、
 * 热更时只传了一半文件、手工改过产物里的某个值。这三种情况的共同点是
 * <b>文件看起来完全正常</b>，只有哈希能发现。
 *
 * <h2>为什么一份清单、且按表名排序</h2>
 * 一次导出可能需要写多个文件（每张表一个）。如果每个文件各带一份自己的哈希，
 * 「这一批是不是同一次导出的」就没人能回答。清单把一批文件绑在一起，并且
 * <b>排序后写出</b>，保证同一份数据两次导出逐字节相同（确定性，见 archive/module-docs/reference/config-strategy-history-2026-12-29.md §14.6）。
 *
 * <h2>清单里没有时间戳</h2>
 * 时间戳会让两次导出的字节不同，从而破坏「两次导出 sha256 相同」这条回归判据。
 * 需要「这是哪一版」时，用 {@link #snapshotId(Path)}：清单自身的 sha256，天然唯一且确定。
 *
 * <p><b>并发</b>：无状态，静态方法可并发调用（只读文件时）。
 */
public final class ConfigManifest {

    /** 清单文件名（在产物目录下）。 */
    public static final String FILE_NAME = "manifest.jsonl";

    private ConfigManifest() {
    }

    /**
     * 清单里的一行。
     *
     * @param table  表的逻辑名（例如 currency），用于「缺了哪张表」的报错定位
     * @param file   产物文件名（例如 item_tbcurrency.json），相对产物目录
     * @param sha256 该文件内容的十六进制 sha256
     * @param bytes  该文件的字节数（与 sha256 一起，能发现「大小对但内容被换」之外的全部情况）
     */
    public record Entry(String table, String file, String sha256, long bytes) {

        public Entry {
            if (table == null || table.isBlank()) {
                throw new IllegalArgumentException("清单行的 table 不能为空");
            }
            if (file == null || file.isBlank()) {
                throw new IllegalArgumentException("清单行的 file 不能为空：" + table);
            }
            if (sha256 == null || sha256.length() != 64) {
                throw new IllegalArgumentException("清单行的 sha256 必须是 64 位十六进制：" + table);
            }
            if (bytes < 0) {
                throw new IllegalArgumentException("清单行的 bytes 不能为负：" + table);
            }
        }
    }

    /**
     * 读清单。
     *
     * @param dir 产物目录
     * @return 清单行（保持文件里的顺序）
     * @throws ConfigTableException 清单缺失、某行格式不对
     */
    public static List<Entry> read(Path dir) {
        Path file = dir.resolve(FILE_NAME);
        if (!Files.isRegularFile(file)) {
            throw new ConfigTableException("产物清单不存在：" + file
                    + "。这份产物不是本工程导出的，或者热更只传了数据文件没传清单");
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ConfigTableException("读不了产物清单：" + file, e);
        }
        List<Entry> entries = new ArrayList<>();
        int lineNo = 0;
        for (String raw : lines) {
            lineNo++;
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            try {
                JsonObject obj = JsonParser.parseString(line).getAsJsonObject();
                entries.add(new Entry(
                        obj.get("table").getAsString(),
                        obj.get("file").getAsString(),
                        obj.get("sha256").getAsString(),
                        obj.get("bytes").getAsLong()));
            } catch (RuntimeException e) {
                throw new ConfigTableException("产物清单第 " + lineNo + " 行格式不对：" + line, e);
            }
        }
        if (entries.isEmpty()) {
            throw new ConfigTableException("产物清单是空的：" + file);
        }
        return List.copyOf(entries);
    }

    /**
     * 校验产物：清单在、每个文件都在且哈希与字节数都对、要求的表都在清单里。
     *
     * @param dir            产物目录
     * @param requiredTables 本进程要用到的表（逻辑名）；空集合表示只校验清单里列出的文件
     * @return 清单行
     * @throws ConfigTableException 任一条件不满足（消息里带期望与实际）
     */
    public static List<Entry> verify(Path dir, Collection<String> requiredTables) {
        List<Entry> entries = read(dir);
        Set<String> presentTables = new LinkedHashSet<>();
        for (Entry entry : entries) {
            presentTables.add(entry.table());
            Path file = dir.resolve(entry.file());
            if (!Files.isRegularFile(file)) {
                throw new ConfigTableException("清单列了「" + entry.table() + "」的文件 "
                        + entry.file() + "，但产物目录里没有它: " + dir);
            }
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(file);
            } catch (IOException e) {
                throw new ConfigTableException("读不了产物文件：" + file, e);
            }
            if (bytes.length != entry.bytes()) {
                throw new ConfigTableException("产物文件「" + entry.file() + "」字节数不符：清单 "
                        + entry.bytes() + "，实际 " + bytes.length
                        + "（文件被改过或只传了一半）");
            }
            String actual = sha256Hex(bytes);
            if (!actual.equals(entry.sha256())) {
                throw new ConfigTableException("产物文件「" + entry.file() + "」哈希不符：清单 "
                        + entry.sha256() + "，实际 " + actual + "（文件被改过）");
            }
        }
        if (requiredTables != null) {
            for (String required : requiredTables) {
                if (!presentTables.contains(required)) {
                    throw new ConfigTableException("产物清单里没有本进程需要的表「" + required
                            + "」；清单里只有 " + presentTables);
                }
            }
        }
        return entries;
    }

    /**
     * 写出清单（按表名排序，保证确定性）。
     *
     * @param dir     产物目录
     * @param entries 清单行（顺序不限，这里会排序）
     * @throws UncheckedIOException 写失败
     */
    public static void write(Path dir, List<Entry> entries) {
        List<Entry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparing(Entry::table));
        StringBuilder sb = new StringBuilder();
        for (Entry entry : sorted) {
            JsonObject obj = new JsonObject();
            obj.addProperty("table", entry.table());
            obj.addProperty("file", entry.file());
            obj.addProperty("sha256", entry.sha256());
            obj.addProperty("bytes", entry.bytes());
            sb.append(obj).append('\n');
        }
        try {
            Files.writeString(dir.resolve(FILE_NAME), sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("写不了产物清单：" + dir.resolve(FILE_NAME), e);
        }
    }

    /**
     * 快照标识：清单文件的 sha256。
     *
     * <p><b>为什么不用时间戳/版本号</b>：热更判重与日志对账需要「同一份产物给出同一个标识，
     * 不同产物给出不同标识」。内容哈希天然满足，且不需要任何人维护版本号。
     *
     * @throws ConfigTableException 清单缺失或读不了
     */
    public static String snapshotId(Path dir) {
        Path file = dir.resolve(FILE_NAME);
        try {
            return sha256Hex(Files.readAllBytes(file));
        } catch (IOException e) {
            throw new ConfigTableException("算不了快照标识，读不了清单：" + file, e);
        }
    }

    /** 十六进制 sha256（小写）。 */
    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(data));
        } catch (NoSuchAlgorithmException e) {
            // JDK 必须提供 SHA-256；拿不到说明运行环境被裁剪过，重试没有意义。
            throw new IllegalStateException("运行环境不提供 SHA-256", e);
        }
    }
}
