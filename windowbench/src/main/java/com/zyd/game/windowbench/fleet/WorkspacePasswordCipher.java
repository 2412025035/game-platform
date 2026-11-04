package com.zyd.game.windowbench.fleet;

import com.zyd.game.base.util.Preconditions;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.DESKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

/**
 * 游戏服配置里数据库口令的<b>解密</b>（{@code Resource_CipherPwd=true} 时）。
 *
 * <h2>这是移植，不是设计</h2>
 * 密文格式是既成事实，不是本工具定义的：{@code msWorkspaceConfig.xml} 里
 * {@code Resource_Password} 存的是「DES/ECB/PKCS5Padding 结果的十六进制大写串」。
 * 所以本类<b>唯一的目标是逐字节兼容</b>，
 * 而不是"选一个更好的加密方案" —— 换方案等于让所有已有配置文件解不出口令，
 * 而现象只是 {@code --zone=auto} 报"密码为空或解密失败"，看不出是算法变了。
 *
 * <h2>密钥为什么不在源码里（2026-10-27 改）</h2>
 * 原来这里写死了一个 16 字节常量（与上游实现逐字节相同）。那个常量既是<b>别人的密钥</b>，
 * 又是<b>能反推出别人产品名的字符串</b> —— 留在源码里等于让每个拿到发行包的人同时拿到
 * "怎么解他们的库口令"和"这套系统原来叫什么"。现在改为<b>由使用者提供</b>：
 * {@code -Dwindowbench.workspace.cipherKey=<密钥>}，没有默认值。
 * <p>
 * <b>代价（必须知道）</b>：不传这个属性时，凡是 {@code Resource_CipherPwd=true} 的配置
 * 都读不出库口令，{@code --zone=auto} 会<b>明确报错</b>（而不是静默当成"没配口令"）。
 * 不想传密钥的人可以改用明文口令（{@code Resource_CipherPwd=false}）。
 *
 * <p>
 * <b>格式由用例锁住</b>：{@code WorkspacePasswordCipherTest} 用固定向量钉住
 * "DES/ECB/PKCS5Padding + 十六进制"这条变换（改密钥常量、模式或编码都会在那里失败）。
 *
 * <h2>边界</h2>
 * <ul>
 *   <li>只做解密。加密方向本工具用不到，不实现（少一份"顺手拿来生成口令"的误用面）；</li>
 *   <li>失败一律抛 {@link IllegalStateException} 并带上"密文长度/字符集"这类可定位信息，
 *       不把 {@code BadPaddingException} 原样抛出去 —— 那个消息对使用者毫无指引；</li>
 *   <li>DES 是 56 位密钥的弱算法。这里保留它只是为了让既有配置可读，
 *       <b>不要</b>用它保护新数据。</li>
 * </ul>
 *
 * <p>
 * 并发约定：无状态（每次调用新建 {@link Cipher}），可在任意线程并发调用。
 */
final class WorkspacePasswordCipher {

    /**
     * 解密密钥的系统属性名。密钥<b>不属于本工具</b>，必须由使用者按目标环境的配置给出。
     * <p>
     * {@link DESKeySpec} 只取前 8 字节（DES 是 56 位有效密钥）—— 这是规格，
     * 不是这里截断了：上游实现同样把整个字符串传进 {@code DESKeySpec} 由它自己取前 8 字节。
     */
    static final String PROP_CIPHER_KEY = "windowbench.workspace.cipherKey";

    private WorkspacePasswordCipher() {
    }

    /**
     * 解密十六进制密文。
     *
     * @param hexCipherText 十六进制密文（大小写均可），不可为 {@code null}
     * @return 明文字符串
     * @throws IllegalStateException 未提供密钥、密文不是合法十六进制、长度为奇数、或解密失败
     */
    static String decrypt(String hexCipherText) {
        Preconditions.checkNotNull(hexCipherText, "待解密的数据库口令不能为 null");
        byte[] cipherBytes = hexToBytes(hexCipherText);
        byte[] keyBytes = resolveKey();
        try {
            DESKeySpec keySpec = new DESKeySpec(keyBytes);
            SecretKeyFactory factory = SecretKeyFactory.getInstance("DES");
            SecretKey key = factory.generateSecret(keySpec);
            // Cipher.getInstance("DES") 等价于 DES/ECB/PKCS5Padding —— 与原始实现用的是同一个变换。
            // 写成完整形式是为了让"这里没有 IV、也没有链式模式"这件事在代码里可见：
            // 相同明文在相同密钥下永远得到相同密文，这也是为什么这套方案不该保护新数据。
            Cipher cipher = Cipher.getInstance("DES/ECB/PKCS5Padding");
            cipher.init(Cipher.DECRYPT_MODE, key);
            return new String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("解密 resource 库口令失败（密文 " + hexCipherText.length()
                    + " 个十六进制字符）：检查 msWorkspaceConfig.xml 的 Resource_Password 是否被手工改过"
                    + "（它必须是密文，而不是明文口令），以及 -D" + PROP_CIPHER_KEY
                    + " 是否与生成密文的那一端一致", e);
        }
    }

    private static byte[] resolveKey() {
        String key = System.getProperty(PROP_CIPHER_KEY);
        if (key == null || key.isEmpty()) {
            throw new IllegalStateException("配置里的库口令是密文（Resource_CipherPwd=true），"
                    + "但本工具没有内置解密密钥 —— 请用 -D" + PROP_CIPHER_KEY + "=<密钥> 提供；"
                    + "不提供就只能改用明文口令（Resource_CipherPwd=false）");
        }
        return key.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] hexToBytes(String hex) {
        Preconditions.checkArgument(hex.length() % 2 == 0,
                "密文必须是偶数个十六进制字符，实际 %s 个", hex.length());
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int high = hexDigit(hex.charAt(i * 2));
            int low = hexDigit(hex.charAt(i * 2 + 1));
            out[i] = (byte) ((high << 4) | low);
        }
        return out;
    }

    private static int hexDigit(char c) {
        int value = Character.digit(c, 16);
        // 用 checkArgument 而不是让 Character.digit 的 -1 参与位运算：
        // 后者会静默算出一个错误的字节，症状是"解密出来的口令是乱码"，
        // 而真正的错误（配置里混进了非十六进制字符）反而被掩盖。
        Preconditions.checkArgument(value >= 0,
                "密文里出现了非十六进制字符: %s", c);
        return value;
    }
}
