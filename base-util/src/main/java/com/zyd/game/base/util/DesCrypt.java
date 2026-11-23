package com.zyd.game.base.util;

import java.security.GeneralSecurityException;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.DESKeySpec;

/**
 * <b>DES/ECB/PKCS5Padding</b> 的字节级加解密：<b>密钥由调用方给</b>（8 字节）。
 *
 * <p><b>定位</b>：替换外部工具类里的同名能力。它只做「算法 + 填充」这一层，
 * 不保管任何密钥 —— 密钥属于调用方的协议（例如 web 侧 Cookie 的 {@code E_KEY}、
 * 资源库口令的 {@code PwdCrypt} 密钥）。
 *
 * <p><b>为什么保留 DES</b>：这是与<b>既有外部系统</b>（web 登录 Cookie）的线格式约定，
 * 换算法等于换协议。新协议不要再用 DES —— 它早已不安全；本类存在的唯一理由是兼容。
 *
 * <p><b>失败语义</b>：密钥长度不对、填充损坏等一律抛 {@link IllegalStateException}
 * （带原因），不返回 {@code null} —— 静默返回空字节会让「解出来是空串」看起来像正常数据。
 *
 * <p><b>并发</b>：无状态；每次调用新建 {@link Cipher}（它不是线程安全的）。
 */
public final class DesCrypt {

    private DesCrypt() {
    }

    /** 加密；返回密文字节。 */
    public static byte[] encrypt(byte[] data, byte[] key) {
        return crypt(Cipher.ENCRYPT_MODE, data, key);
    }

    /** 解密；返回明文字节。 */
    public static byte[] decrypt(byte[] data, byte[] key) {
        return crypt(Cipher.DECRYPT_MODE, data, key);
    }

    private static byte[] crypt(int mode, byte[] data, byte[] key) {
        if (data == null || key == null) {
            throw new IllegalArgumentException("<DesCrypt> data / key 不能为 null");
        }
        try {
            DESKeySpec keySpec = new DESKeySpec(key);
            SecretKey secretKey = SecretKeyFactory.getInstance("DES").generateSecret(keySpec);
            Cipher cipher = Cipher.getInstance("DES");
            cipher.init(mode, secretKey);
            return cipher.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("<DesCrypt> " + (mode == Cipher.ENCRYPT_MODE ? "加密" : "解密")
                    + "失败（密钥长度应为 8 字节，密文需为 PKCS5 填充）", e);
        }
    }
}
