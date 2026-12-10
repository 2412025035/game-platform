package com.zyd.game.gameserver.db.crypto;

import java.nio.charset.StandardCharsets;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.DESKeySpec;

/**
 * 资源库口令的加解密：<b>DES / ECB / PKCS5Padding + 大写十六进制</b>。
 *
 * <p><b>定位</b>：退出外部数据库访问层（{@code dbconnector}）的第 1 片（S1）产物。
 * 资源库 {@code PhysicalDbSource.AccountLevel1..3} 里存的是<b>加密后的</b>口令，
 * 连库前必须用同一套算法解出明文。**在 S4 切换之前，只有 {@code PwdCryptTest} 在用它。**
 *
 * <p><b>算法与密钥必须与运维工具一致</b>：资源库里的密文是部署方用同一套算法生成的，
 * 算法细节差一点（填充方式、编码、大小写）或密钥差一个字符，现象都是「连不上库 / 账号密码错」，
 * 从错误信息上完全看不出是解密的问题。所以：
 * <ul>
 *   <li>密钥固定为 {@code ~!z@y#d$g%a^m&e*}（16 个 ASCII 字符，DES 只取前 8 字节）；</li>
 *   <li>{@code Cipher.getInstance("DES")} 在 JDK 上的默认变换就是 {@code DES/ECB/PKCS5Padding}；</li>
 *   <li>密文是<b>大写</b>十六进制、无分隔符；解析时大小写都接受（与既有实现的 {@code Integer.parseInt(..,16)} 一致）。</li>
 * </ul>
 * 判据见 {@code PwdCryptTest}：它固定了 4 组「密文 → 明文」向量（向量由本类按当前密钥生成），
 * 以及「加密后再解密必须回到原文」。
 *
 * <p><b>密钥轮换的后果（2026-12-03）</b>：密钥已从旧值换成上面这个。用旧密钥加密的密文
 * <b>解不开</b>，失败发生在 {@code ResourceDbConfigLoader} 读资源库那一步并指名库组与库别名。
 * 已有部署在升级前必须用运维工具按新密钥重加密 {@code PhysicalDbSource.AccountLevel1..3}
 * （或临时把 {@code cipherPwd} 置为 {@code false} 并改存明文，仅限本地）。
 *
 * <p><b>字符集的边界（必须知道）</b>：旧实现用的是 {@code String#getBytes()}（平台默认字符集），
 * 本类固定用 UTF-8。密钥与十六进制密文都是 ASCII，所以两者<b>永远等价</b>；
 * 只有「明文口令里含非 ASCII 字符」时才会有差异 —— 现有口令都是 ASCII，
 * 若将来要支持中文口令，必须先确认历史数据是用哪个字符集加密的。
 *
 * <p><b>并发</b>：无状态；{@link Cipher} 每次新建（它本身不是线程安全的）。
 *
 * <p><b>不要打印口令</b>：本类的异常消息里只有「解密失败」，不带密文与明文。
 */
public final class PwdCrypt {

    private static final String KEY = "~!z@y#d$g%a^m&e*";

    private static final String DES = "DES";

    private PwdCrypt() {
    }

    /**
     * 解密一个十六进制密文。
     *
     * @param cipherHex 大写或小写的十六进制串；长度必须是偶数
     * @return 明文
     * @throws IllegalStateException 密文不是合法十六进制，或解密失败（密钥/填充不匹配）
     */
    public static String decrypt(String cipherHex) {
        if (cipherHex == null) {
            throw new IllegalStateException("<PwdCrypt> 密文为 null");
        }
        byte[] cipherBytes = hexToBytes(cipherHex);
        try {
            Cipher cipher = Cipher.getInstance(DES);
            cipher.init(Cipher.DECRYPT_MODE, secretKey());
            return new String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8);
        } catch (Exception e) {
            // 不回显密文/明文：这里是口令路径。
            throw new IllegalStateException("<PwdCrypt> 解密失败（密文长度 " + cipherBytes.length + " 字节）", e);
        }
    }

    /**
     * 加密一个明文（生成资源库里的那种密文）。
     *
     * <p>生产路径不需要它（资源库里的密文由运维工具生成），保留是为了让对照用例能自证往返。
     *
     * @param plain 明文；{@code null} 返回 {@code null}
     */
    public static String encrypt(String plain) {
        if (plain == null) {
            return null;
        }
        try {
            Cipher cipher = Cipher.getInstance(DES);
            cipher.init(Cipher.ENCRYPT_MODE, secretKey());
            return bytesToHex(cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("<PwdCrypt> 加密失败", e);
        }
    }

    private static SecretKey secretKey() throws Exception {
        DESKeySpec spec = new DESKeySpec(KEY.getBytes(StandardCharsets.UTF_8));
        return SecretKeyFactory.getInstance(DES).generateSecret(spec);
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            String hex = Integer.toHexString(b & 0xFF);
            if (hex.length() == 1) {
                sb.append('0');
            }
            sb.append(hex);
        }
        return sb.toString().toUpperCase();
    }

    private static byte[] hexToBytes(String hex) {
        if ((hex.length() % 2) != 0) {
            throw new IllegalStateException("<PwdCrypt> 密文不是合法的十六进制：长度为奇数（" + hex.length() + "）");
        }
        byte[] result = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            try {
                result[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
            } catch (NumberFormatException e) {
                throw new IllegalStateException("<PwdCrypt> 密文不是合法的十六进制：位置 " + i, e);
            }
        }
        return result;
    }
}
