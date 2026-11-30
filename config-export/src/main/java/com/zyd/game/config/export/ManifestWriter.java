package com.zyd.game.config.export;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/**
 * <b>产物清单</b>：每张表一行，记录文件名、行数与 sha256。
 *
 * <h2>为什么清单要单独一个文件</h2>
 * 产物规范第 11 条：<b>产物里不放元信息</b>（版本、时间戳、hash 都不放）。
 * 一旦把生成时间写进产物，每次导出都会产生一次全文件 diff —— 而内容其实没变。
 * 元信息放这里，产物就永远只反映数据本身。
 *
 * <h2>为什么清单也是 JSONL</h2>
 * 与产物同一种格式、同一套转义规则、同样能逐行 diff；不需要额外引入 JSON 库
 * （本模块没有 gson，字段只有表名、文件名、行数、hash，手写足够）。
 *
 * <h2>确定性</h2>
 * 条目按表名排序；清单里<b>不写生成时间</b>。同一份输入两次导出，清单也逐字节相同 ——
 * 否则「清单变了」会被误读成「产物变了」。
 *
 * <p><b>并发</b>：无状态。
 */
public final class ManifestWriter {

    /** 清单文件名。 */
    public static final String FILE_NAME = "manifest.jsonl";

    /** 格式版本：产物结构变化时加一，读取方据此决定怎么解析。 */
    public static final int FORMAT = 1;

    private ManifestWriter() {
    }

    /**
     * 一条产物记录。
     *
     * @param table  产物名（{@code prop}）
     * @param file   文件名（{@code prop.jsonl}）
     * @param rows   记录条数
     * @param sha256 文件内容的 sha256（小写十六进制）
     */
    public record Entry(String table, String file, int rows, String sha256) {
    }

    /**
     * 渲染清单（JSONL，按表名排序）。
     *
     * @param entries 条目
     * @return 文件内容（UTF-8 字节，LF，末尾一个换行）
     */
    public static byte[] render(List<Entry> entries) {
        List<Entry> sorted = new ArrayList<>(entries);
        sorted.sort(Comparator.comparing(Entry::table));
        StringBuilder text = new StringBuilder();
        for (Entry entry : sorted) {
            text.append('{')
                    .append("\"format\":").append(FORMAT).append(',')
                    .append("\"table\":\"").append(entry.table()).append("\",")
                    .append("\"file\":\"").append(entry.file()).append("\",")
                    .append("\"rows\":").append(entry.rows()).append(',')
                    .append("\"sha256\":\"").append(entry.sha256()).append('"')
                    .append("}\n");
        }
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 计算 sha256（小写十六进制）。 */
    public static String sha256(byte[] content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(content));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 不提供 SHA-256", e);
        }
    }
}
