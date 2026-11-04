package com.zyd.game.base.util;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * 摘要工具：MD5 的<b>两种</b>十六进制表示。
 *
 * <h2>为什么是两个方法而不是一个（这不是重复，是兼容性）</h2>
 * 本工程里 MD5 只有一个真实用途：管理员凭据比对
 * （{@code AdminMessageHandler.matchesSuperCredentials} 拿配置里的
 * {@code admin.superUserMd5} 与现场算出的值做 {@code equalsIgnoreCase}）。
 * 那个配置值是由旧实现的 MD5 算出来的，而它的写法是
 * {@code new BigInteger(1, digest).toString(16)} ——
 * <b>不做左侧补零</b>。于是摘要首字节为 0x00..0x0F 时，结果只有 31 个字符（约 1/16 的输入），
 * 而不是标准的 32 个。这不是笔误，是既成事实：已有部署的配置文件里存的就是这种值。
 *
 * <p>
 * 所以这里提供两个方法，<b>名字必须能看出区别</b>：
 * <ul>
 *   <li>{@link #md5Hex(String)} —— 标准形式，定长 32 字符、小写、补零。
 *       新代码（新配置项、缓存键、日志指纹）一律用它；</li>
 *   <li>{@link #md5UnpaddedHex(String)} —— <b>旧形式</b>，不补零。
 *       只用于与既有配置文件里的值比对，不要在新地方用。</li>
 * </ul>
 * 把两者合并成一个「顺手修好补零」的方法，后果是已有部署的管理员全部登不上 ——
 * 而且现象是「密码明明没改却提示鉴权失败」，几乎不会有人想到是摘要格式变了。
 *
 * <h2>编码</h2>
 * 字符串按 UTF-8 取字节。旧实现写的是 {@code str.getBytes()}（平台默认编码），
 * 而 JDK 18 起（JEP 400）平台默认编码就是 UTF-8，所以两者对当前运行环境是同一份字节；
 * 这里写成显式 UTF-8，是为了让「换一台机器结果不同」这件事从可能变成不可能。
 *
 * <p>
 * 并发约定：全部是纯静态函数，无状态。{@link MessageDigest} 是<b>有状态且非线程安全</b>的，
 * 所以每次调用都新建实例，不做实例缓存 —— 这里的调用量是「每次管理命令鉴权一次」，
 * 缓存带来的复杂度（加锁或 ThreadLocal）换不来收益。
 *
 * <p>
 * 定位：对外 API（消费方可以直接用），但<b>不要</b>把它当作口令散列方案 ——
 * MD5 无盐、可暴力破解，这里保留它只是因为既有配置文件的格式已经是它。
 * 新增的凭据存储请用 PBKDF2 / bcrypt / Argon2。
 */
public final class Digests {

    private static final char[] LOWER_HEX = "0123456789abcdef".toCharArray();

    private Digests() {
    }

    /**
     * 标准 MD5 十六进制串：定长 32 字符、小写、左侧补零。
     *
     * @param text 待摘要文本（按 UTF-8 取字节），不可为 {@code null}
     * @return 32 个字符的小写十六进制串
     */
    public static String md5Hex(String text) {
        return md5Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 标准 MD5 十六进制串：定长 32 字符、小写、左侧补零。
     *
     * @param bytes 待摘要字节，不可为 {@code null}
     * @return 32 个字符的小写十六进制串
     */
    public static String md5Hex(byte[] bytes) {
        byte[] digest = md5(bytes);
        char[] out = new char[digest.length * 2];
        for (int i = 0; i < digest.length; i++) {
            int value = digest[i] & 0xFF;
            out[i * 2] = LOWER_HEX[value >>> 4];
            out[i * 2 + 1] = LOWER_HEX[value & 0x0F];
        }
        return new String(out);
    }

    /**
     * <b>旧形式</b>的 MD5 十六进制串：小写、<b>不补零</b>（长度 1..32）。
     * <p>
     * 与已删除的旧实现 {@code md5(String)} 逐字节等价
     * （{@code new BigInteger(1, digest).toString(16)}）。
     * <b>只用于与既有配置文件里的 {@code admin.superUserMd5} / {@code admin.superPasswordMd5}
     * 比对</b>；新代码用 {@link #md5Hex(String)}。
     *
     * @param text 待摘要文本（按 UTF-8 取字节），不可为 {@code null}
     * @return 小写十六进制串，可能短于 32 个字符
     */
    public static String md5UnpaddedHex(String text) {
        return md5UnpaddedHex(text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * <b>旧形式</b>的 MD5 十六进制串：小写、不补零。理由见 {@link #md5UnpaddedHex(String)}。
     *
     * @param bytes 待摘要字节，不可为 {@code null}
     * @return 小写十六进制串，可能短于 32 个字符
     */
    public static String md5UnpaddedHex(byte[] bytes) {
        return new BigInteger(1, md5(bytes)).toString(16);
    }

    private static byte[] md5(byte[] bytes) {
        try {
            return MessageDigest.getInstance("MD5").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            // 不可能发生：MD5 是 JCA 规范强制要求每个实现都提供的算法。
            // 写成 UnsupportedOperationException 而不是静默返回空值，是为了让
            // "某天真的没有 MD5"表现为一次明确的失败，而不是所有鉴权都莫名其妙地不通过。
            throw new UnsupportedOperationException("当前 JVM 不提供 MD5 摘要算法", e);
        }
    }
}
