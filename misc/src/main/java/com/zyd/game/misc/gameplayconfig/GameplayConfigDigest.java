package com.zyd.game.misc.gameplayconfig;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Map;
import java.util.TreeMap;

/**
 * 一份玩法配置内容的<b>摘要</b>：让「版本不同但内容相同」这件事可判。
 *
 * <p><b>为什么需要摘要</b>：发布是幂等的最后一道闸 —— 运维重复点一次发布、或者
 * 「写库成功但应答丢了」的重试，都应该<b>不涨版本号</b>。没有摘要就只能靠人工保证，
 * 而涨上去的版本号会让所有客户端白拉一遍内容。
 *
 * <p><b>口径（改动会破坏幂等判定，不要随手改）</b>：把条目按 {@code ConfigKey} 升序
 * （{@link TreeMap} 的自然序，按 UTF-16 码元比较）拼成 {@code 键 \t 值 \n}，
 * 取 UTF-8 字节的 SHA-256，输出小写十六进制。
 * <ul>
 *   <li>排序：{@code Map} 的迭代顺序不稳定（{@code HashMap} 按哈希），不排序会让同一份内容
 *       算出两个摘要 —— 现象是「什么都没改，版本号却一直涨」；</li>
 *   <li>分隔符用制表符与换行：键与值都可能含普通标点，用它们做分隔才不会被内容本身伪造；</li>
 *   <li>{@code null} 值按空串处理：库里的 {@code Value} 是 {@code NOT NULL}，出现 {@code null}
 *       只可能是调用方漏填，这里按空串算而不是抛 —— 摘要不是校验层，校验在
 *       {@link GameplayConfigPublisher}。</li>
 * </ul>
 *
 * <p><b>并发</b>：无状态（{@link MessageDigest} 每次新建），可跨线程共享。
 */
public final class GameplayConfigDigest {

    /** 摘要的十六进制长度（SHA-256 = 32 字节）。与 {@code CHAR(64)} 列一致。 */
    public static final int HEX_LENGTH = 64;

    private GameplayConfigDigest() {
    }

    /**
     * 算一份内容的摘要。
     *
     * @param entries 条目（键 → 值）；{@code null} 视为空
     * @return 64 位小写十六进制串
     */
    public static String of(Map<String, String> entries) {
        StringBuilder text = new StringBuilder(entries == null ? 0 : entries.size() * 32);
        if (entries != null) {
            for (Map.Entry<String, String> entry : new TreeMap<String, String>(entries).entrySet()) {
                text.append(entry.getKey()).append('\t')
                        .append(entry.getValue() == null ? "" : entry.getValue()).append('\n');
            }
        }
        return sha256Hex(text.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Hex(byte[] bytes) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 必须实现的算法（Java SE 规范要求），缺了说明运行环境本身不合法。
            throw new IllegalStateException("运行环境缺少 SHA-256（JDK 必须实现它）", e);
        }
        byte[] hash = digest.digest(bytes);
        StringBuilder hex = new StringBuilder(hash.length * 2);
        for (byte value : hash) {
            hex.append(Character.forDigit((value >> 4) & 0xF, 16));
            hex.append(Character.forDigit(value & 0xF, 16));
        }
        return hex.toString();
    }
}
