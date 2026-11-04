package com.zyd.game.engine.transport.kcp;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;

import javax.crypto.AEADBadTagException;

import org.junit.Test;

/**
 * {@link KcpAead} 的纯逻辑验收：格式、唯一性、认证、以及“配错了必须启动期失败”。
 *
 * <h2>为什么必须单独测</h2>
 * AEAD 的错误大多是<b>静默</b>的：nonce 重复不会报错（只会毁掉 GCM 的安全性）；
 * 把 tag 长度写成 12 也能“跑通”；密钥写错 1 个字节表现为“全部超时”。
 * 所以这里把每条不变量都变成确定性断言。
 *
 * <h2>敏感性验证（1:1，改这块后照做）</h2>
 * <ul>
 * <li>把 {@link KcpAead.Outbound#nextNonce()} 改成“每次返回全零” →
 * {@code twoEncryptionsUseDifferentNonces} 失败（GCM 的 nonce 唯一性被破坏）；</li>
 * <li>去掉 {@code updateAAD} → {@code tamperedHeaderIsRejected} 失败（改 keyId 仍能解开）；</li>
 * <li>把 tag 长度从 128 位改成 96 位 → {@code overheadMatchesHeaderAndTag} 与
 * {@code ciphertextLengthIsPlaintextPlusOverhead} 失败。</li>
 * </ul>
 */
public class KcpAeadTest {

    private static final String KEY_A = "000102030405060708090a0b0c0d0e0f"
            + "101112131415161718191a1b1c1d1e1f";
    private static final String KEY_B = "ffeeddccbbaa99887766554433221100"
            + "ffeeddccbbaa99887766554433221100";

    /** 往返：密文比明文多 {@link KcpAead#OVERHEAD} 字节，解出来逐字节一致。 */
    @Test
    public void roundTripPreservesBytes() throws Exception {
        KcpAead aead = KcpAead.fromHex(KEY_A, 7, "test");
        byte[] plaintext = "hello-aead".getBytes(StandardCharsets.UTF_8);
        byte[] ciphertext = aead.encrypt(plaintext, 0, plaintext.length, aead.newOutbound());

        assertEquals("密文长度 = 明文 + 固定开销",
                plaintext.length + KcpAead.OVERHEAD, ciphertext.length);
        assertEquals("版本字节", KcpAead.VERSION, ciphertext[0]);
        assertArrayEquals("解密必须逐字节还原", plaintext, aead.decrypt(ciphertext, 0, ciphertext.length));
    }

    /** 同一连接连续加密：nonce 必须不同（GCM 的红线）。 */
    @Test
    public void twoEncryptionsUseDifferentNonces() {
        KcpAead aead = KcpAead.fromHex(KEY_A, 1, "test");
        KcpAead.Outbound outbound = aead.newOutbound();
        byte[] plaintext = {1, 2, 3};

        byte[] first = aead.encrypt(plaintext, 0, plaintext.length, outbound);
        byte[] second = aead.encrypt(plaintext, 0, plaintext.length, outbound);

        byte[] nonce1 = Arrays.copyOfRange(first, 5, 5 + KcpAead.NONCE_BYTES);
        byte[] nonce2 = Arrays.copyOfRange(second, 5, 5 + KcpAead.NONCE_BYTES);
        assertFalse("同一连接的两个数据报不能复用 nonce（GCM 复用 nonce 会泄漏明文异或与认证密钥）",
                Arrays.equals(nonce1, nonce2));
        assertNotEquals("密文也必须不同", Arrays.toString(first), Arrays.toString(second));
    }

    /** 改密文任意一个字节 → tag 校验失败（不能解出乱码）。 */
    @Test
    public void tamperedCiphertextIsRejected() {
        KcpAead aead = KcpAead.fromHex(KEY_A, 1, "test");
        byte[] plaintext = "payload".getBytes(StandardCharsets.UTF_8);
        byte[] ciphertext = aead.encrypt(plaintext, 0, plaintext.length, aead.newOutbound());
        ciphertext[ciphertext.length - 1] ^= 0x01;

        try {
            aead.decrypt(ciphertext, 0, ciphertext.length);
            fail("改过密文必须认证失败");
        } catch (AEADBadTagException expected) {
            // 预期
        }
    }

    /** 改明文头（keyId）→ 认证失败（AAD 把明文头绑进了认证范围）。 */
    @Test
    public void tamperedHeaderIsRejected() {
        KcpAead aead = KcpAead.fromHex(KEY_A, 1, "test");
        byte[] plaintext = "payload".getBytes(StandardCharsets.UTF_8);
        byte[] ciphertext = aead.encrypt(plaintext, 0, plaintext.length, aead.newOutbound());
        ciphertext[1] ^= 0x01; // keyId 的第一个字节

        try {
            aead.decrypt(ciphertext, 0, ciphertext.length);
            fail("改过 keyId 必须认证失败（AAD 覆盖了明文头）");
        } catch (AEADBadTagException expected) {
            // 预期
        }
    }

    /** 用另一把钥匙解密 → 失败。 */
    @Test
    public void wrongKeyIsRejected() {
        KcpAead sender = KcpAead.fromHex(KEY_A, 1, "test");
        KcpAead receiver = KcpAead.fromHex(KEY_B, 1, "test");
        byte[] plaintext = "payload".getBytes(StandardCharsets.UTF_8);
        byte[] ciphertext = sender.encrypt(plaintext, 0, plaintext.length, sender.newOutbound());

        try {
            receiver.decrypt(ciphertext, 0, ciphertext.length);
            fail("不同密钥必须认证失败");
        } catch (AEADBadTagException expected) {
            // 预期
        }
    }

    /** 配了 aead 块却没写 key → 启动期失败（绝不静默退回明文）。 */
    @Test
    public void missingKeyFailsVisibly() {
        try {
            KcpAead.fromHex(null, 1, "transportEngines[0]");
            fail("配了 aead 却没有 key 时必须启动期失败");
        } catch (IllegalStateException e) {
            assertTrue("异常必须点名端点与键：" + e.getMessage(),
                    e.getMessage().contains("transportEngines[0]") && e.getMessage().contains("key"));
            assertTrue("异常必须说明不会静默退回明文：" + e.getMessage(),
                    e.getMessage().contains("明文"));
        }
    }

    /** hex 非法 → 启动期失败。 */
    @Test
    public void invalidHexFailsVisibly() {
        try {
            KcpAead.fromHex("0x" + KEY_A, 1, "transportEngines[0]");
            fail("0x 前缀不是合法的 hex 输入，必须失败");
        } catch (IllegalStateException e) {
            assertTrue("异常必须点名 kcp.aead.key：" + e.getMessage(),
                    e.getMessage().contains("kcp.aead.key"));
        }
    }

    /** 长度不是 32 字节 → 启动期失败。 */
    @Test
    public void wrongLengthFailsVisibly() {
        try {
            KcpAead.fromHex(KEY_A.substring(0, 32), 1, "transportEngines[0]");
            fail("16 字节密钥必须被拒绝（只支持 AES-256）");
        } catch (IllegalStateException e) {
            assertTrue("异常必须说明期望长度：" + e.getMessage(),
                    e.getMessage().contains(String.valueOf(KcpAead.KEY_BYTES)));
        }
    }

    /** keyId 非正数 → 启动期失败。 */
    @Test
    public void nonPositiveKeyIdFailsVisibly() {
        try {
            KcpAead.fromHex(KEY_A, 0, "transportEngines[0]");
            fail("keyId=0 必须被拒绝");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("keyId"));
        }
    }

    /** toString 不能泄漏密钥（日志与异常里都可能出现它）。 */
    @Test
    public void toStringDoesNotLeakTheKey() {
        KcpAead aead = KcpAead.fromHex(KEY_A, 3, "test");
        String text = aead.toString();
        assertTrue("toString 必须带 keyId：" + text, text.contains("keyId=3"));
        assertFalse("toString 不能包含密钥 hex：" + text, text.contains(KEY_A));
        assertTrue("toString 必须遮蔽密钥：" + text, text.contains("****"));
    }

    /** 固定开销 = 明文头（1+4+12）+ tag（16）= 33。 */
    @Test
    public void overheadMatchesHeaderAndTag() {
        assertEquals("明文头 = 版本(1) + keyId(4) + nonce(12)", 17, KcpAead.HEADER_BYTES);
        assertEquals("固定开销 = 明文头 + GCM tag(16)", 33, KcpAead.OVERHEAD);
        assertEquals(KcpAead.OVERHEAD, KcpAead.fromHex(KEY_A, 1, "test").overhead());
    }

    /** 密文短于固定开销 → 明确失败（不是数组越界）。 */
    @Test
    public void shortDatagramIsRejected() {
        KcpAead aead = KcpAead.fromHex(KEY_A, 1, "test");
        try {
            aead.decrypt(new byte[KcpAead.OVERHEAD - 1], 0, KcpAead.OVERHEAD - 1);
            fail("短于固定开销的数据报必须被拒绝");
        } catch (AEADBadTagException expected) {
            // 预期
        }
    }

    /** hex 文本长度是 64（文档与异常消息都引用它）。 */
    @Test
    public void requiredHexLengthIsDocumented() {
        assertEquals(64, KcpAead.requiredHexChars());
        assertEquals(64, KEY_A.length());
        assertEquals(32, HexFormat.of().parseHex(KEY_A).length);
    }
}
