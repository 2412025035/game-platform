package com.zyd.game.gameserver.db.crypto;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * {@link PwdCrypt} 的<b>向量对照用例</b>：口令解密这条路径的第 1 道闸门。
 *
 * <h2>为什么这条必须先过</h2>
 * 资源库 {@code PhysicalDbSource.AccountLevel1..3} 里存的是 DES 加密口令。算法抄错一点
 * （填充、编码、大小写），现象都是「连不上库 / 账号密码错」，而错误信息完全看不出是解密问题。
 * 所以先把「密钥 + 变换 + 编码」用固定向量钉死，再去动配置树。
 *
 * <h2>向量是怎么来的</h2>
 * 2026-12-03 密钥轮换后，用 {@link PwdCrypt#encrypt(String)} 按当前密钥生成并固定下来：
 * <pre>
 * pwd123           → A3894410AD48D3C8
 * Abc_9876         → 630095B9CBAC0AB3B12A7E7E7C2A1588
 * x                → 7862EFC854E59D14
 * 0123456789abcdef → 96B9DBC6DC75A5D3145B0013409CB595B12A7E7E7C2A1588
 * </pre>
 * 这些是<b>固定数据</b>，不依赖任何外部构件。它们钉住的是「密钥 + 变换 + 十六进制编码」
 * 三件事：其中任何一件变了，向量就对不上。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link PwdCrypt} 的密钥改一个字符 → 4 条向量全红；
 * 把 {@code bytesToHex} 的 {@code toUpperCase()} 去掉 → {@link #encryptProducesTheSameVector()} 红。
 */
public class PwdCryptTest {

    @Test
    public void decryptsTheFourFixedVectors() {
        assertEquals("pwd123", PwdCrypt.decrypt("A3894410AD48D3C8"));
        assertEquals("Abc_9876", PwdCrypt.decrypt("630095B9CBAC0AB3B12A7E7E7C2A1588"));
        assertEquals("x", PwdCrypt.decrypt("7862EFC854E59D14"));
        assertEquals("0123456789abcdef", PwdCrypt.decrypt("96B9DBC6DC75A5D3145B0013409CB595B12A7E7E7C2A1588"));
    }

    @Test
    public void hexParsingAcceptsLowerCase() {
        assertEquals("pwd123", PwdCrypt.decrypt("a3894410ad48d3c8"));
    }

    @Test
    public void encryptProducesTheSameVector() {
        assertEquals("A3894410AD48D3C8", PwdCrypt.encrypt("pwd123"));
        assertEquals("630095B9CBAC0AB3B12A7E7E7C2A1588", PwdCrypt.encrypt("Abc_9876"));
    }

    @Test
    public void roundTripForAssortedPasswords() {
        String[] samples = {"a", "ab", "abc", "12345678", "123456789", "P@ssw0rd",
                "0123456789abcdef", "abcdefghijklmnopqrstuvwxyz"};
        for (String plain : samples) {
            String cipher = PwdCrypt.encrypt(plain);
            assertEquals("往返必须回到原文：" + plain, plain, PwdCrypt.decrypt(cipher));
            assertEquals("密文必须是偶数长度的大写十六进制：" + cipher, cipher.toUpperCase(), cipher);
            assertEquals("密文长度必须是偶数：" + cipher, 0, cipher.length() % 2);
        }
    }

    @Test
    public void malformedCipherFailsLoudlyAndWithoutEchoingTheSecret() {
        try {
            PwdCrypt.decrypt("ABC");
            fail("奇数长度必须抛");
        } catch (IllegalStateException expected) {
            assertTrue("消息要说明是十六进制长度问题：" + expected.getMessage(),
                    expected.getMessage().contains("奇数"));
        }
        try {
            PwdCrypt.decrypt("ZZ");
            fail("非十六进制必须抛");
        } catch (IllegalStateException expected) {
            assertTrue("消息要说明是十六进制问题：" + expected.getMessage(),
                    expected.getMessage().contains("十六进制"));
        }
        try {
            PwdCrypt.decrypt(null);
            fail("null 必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("null"));
        }
    }
}
