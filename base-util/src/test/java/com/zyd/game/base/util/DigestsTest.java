package com.zyd.game.base.util;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link Digests} 的验收：两种十六进制形式各自的行为，以及<b>它们确实不同</b>。
 *
 * <p>
 * 最后一条（差异用例）是本类的重点。只测「标准形式 32 位」会漏掉真正的风险：
 * 旧形式在摘要首字节小于 0x10 时短一位，若有人把它「顺手修好」成补零，
 * 已有部署的管理员会全部鉴权失败，而所有针对标准形式的用例仍然全绿。
 */
public class DigestsTest {

    /** MD5("123456") 的公开已知值，用来证明实现没算错。 */
    private static final String MD5_OF_123456 = "e10adc3949ba59abbe56e057f20f883e";

    @Test
    public void md5HexShouldBeTheStandardThirtyTwoCharForm() {
        assertEquals(MD5_OF_123456, Digests.md5Hex("123456"));
        assertEquals(32, Digests.md5Hex("123456").length());
    }

    @Test
    public void md5HexShouldBeLowerCase() {
        assertEquals(Digests.md5Hex("123456").toLowerCase(), Digests.md5Hex("123456"));
    }

    /**
     * 首字节 0x0B 的输入：标准形式补零成 32 位，旧形式只有 31 位。
     * <p>
     * 期望值由 {@code System.Security.Cryptography.MD5} 独立算出
     * （{@code MD5("kcp0") = 0b41d4e9e15601e7189f2fab09fc9639}），
     * 不是拿本类的输出反过来当期望。
     */
    @Test
    public void unpaddedFormShouldDropLeadingZeroOfTheFirstByte() {
        String standard = Digests.md5Hex("kcp0");
        String legacy = Digests.md5UnpaddedHex("kcp0");

        assertEquals("0b41d4e9e15601e7189f2fab09fc9639", standard);
        assertEquals("b41d4e9e15601e7189f2fab09fc9639", legacy);
        assertEquals(31, legacy.length());
        assertEquals("旧形式必须是标准形式去掉首个 0，而不是另一种摘要", standard.substring(1), legacy);
    }

    @Test
    public void bothFormsShouldAgreeWhenTheDigestHasNoLeadingZero() {
        assertEquals(Digests.md5Hex("123456"), Digests.md5UnpaddedHex("123456"));
    }

    /**
     * 编码必须是 UTF-8（而不是平台默认）：换一台机器结果不能变。
     * <p>
     * 用中文输入把差异暴露出来 —— 纯 ASCII 输入在任何编码下字节都相同，测不出这条。
     */
    @Test
    public void textShouldBeEncodedAsUtf8() {
        byte[] utf8 = "中文".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(Digests.md5Hex(utf8), Digests.md5Hex("中文"));
        assertEquals(Digests.md5UnpaddedHex(utf8), Digests.md5UnpaddedHex("中文"));
    }

    @Test
    public void byteOverloadsShouldMatchStringOverloads() {
        byte[] bytes = "abc".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(Digests.md5Hex("abc"), Digests.md5Hex(bytes));
        assertEquals(Digests.md5UnpaddedHex("abc"), Digests.md5UnpaddedHex(bytes));
    }

    @Test
    public void emptyInputShouldStillProduceAFixedLengthHash() {
        assertEquals(32, Digests.md5Hex("").length());
        assertFalse(Digests.md5Hex("").isEmpty());
        assertTrue(Digests.md5UnpaddedHex("").length() <= 32);
    }
}
