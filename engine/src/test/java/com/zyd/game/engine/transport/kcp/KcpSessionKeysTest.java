package com.zyd.game.engine.transport.kcp;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.charset.StandardCharsets;

import javax.crypto.AEADBadTagException;

import org.junit.Test;

/**
 * {@link KcpSessionKeys} 的纯逻辑验收：<b>两端必须算出同一把钥匙</b>，且不同凭证/不同 PSK
 * 不能互相解开。
 *
 * <h2>为什么必须测“两端一致”</h2>
 * 派生算法是<b>协议</b>：客户端与服务端各写一份（本仓库里客户端是压测端/将来的 SDK）。
 * 任何一处字节顺序、info 字符串、HMAC 用法不同，表现都是“认领一直失败/所有包解不开”，
 * 而两边都不会报“算法不一致”。所以这里用“A 加密、B 解密”来验证，而不是只比较 keyId。
 *
 * <h2>敏感性验证（1:1，改派生算法后照做）</h2>
 * <ul>
 * <li>把 {@code EXPAND_INFO} 的 {@code 0x01} 去掉 → 两端仍然一致（都改了），本用例仍通过 ——
 * 这条说明“单侧改”才会出问题，所以升级时必须客户端/服务端同版本；</li>
 * <li>把 keyId 改成固定 {@code psk.keyId()} → {@code derivedKeyIdDiffersFromPskKeyId} 失败；</li>
 * <li>把 ticket 换成固定值 → {@code differentTicketsDeriveDifferentKeys} 失败。</li>
 * </ul>
 */
public class KcpSessionKeysTest {

    private static final String KEY_HEX = "000102030405060708090a0b0c0d0e0f"
            + "101112131415161718191a1b1c1d1e1f";

    private static final byte[] TICKET_A = ticket((byte) 0x11);
    private static final byte[] TICKET_B = ticket((byte) 0x22);

    /** 两端（同一 PSK + 同一凭证）算出的钥匙必须能互相加解密。 */
    @Test
    public void bothSidesDeriveTheSameKey() throws Exception {
        KcpAead psk = KcpAead.fromHex(KEY_HEX, 7, "test");
        KcpAead serverSide = KcpSessionKeys.derive(psk, TICKET_A);
        KcpAead clientSide = KcpSessionKeys.derive(psk, TICKET_A);

        assertEquals("keyId 必须两端一致", serverSide.keyId(), clientSide.keyId());

        byte[] plaintext = "derived-key".getBytes(StandardCharsets.UTF_8);
        byte[] ciphertext = clientSide.encrypt(plaintext, 0, plaintext.length, clientSide.newOutbound());
        assertArrayEquals("客户端加密、服务端必须能解开", plaintext,
                serverSide.decrypt(ciphertext, 0, ciphertext.length));
    }

    /** 不同凭证 → 不同钥匙（一条会话的钥匙泄漏不影响另一条）。 */
    @Test
    public void differentTicketsDeriveDifferentKeys() throws Exception {
        KcpAead psk = KcpAead.fromHex(KEY_HEX, 7, "test");
        KcpAead first = KcpSessionKeys.derive(psk, TICKET_A);
        KcpAead second = KcpSessionKeys.derive(psk, TICKET_B);

        assertNotEquals("不同凭证必须派生不同的 keyId", first.keyId(), second.keyId());

        byte[] plaintext = "session-a".getBytes(StandardCharsets.UTF_8);
        byte[] ciphertext = first.encrypt(plaintext, 0, plaintext.length, first.newOutbound());
        try {
            second.decrypt(ciphertext, 0, ciphertext.length);
            fail("用另一条会话的钥匙必须解不开");
        } catch (AEADBadTagException expected) {
            // 预期
        }
    }

    /** 不同 PSK + 同一凭证 → 不同钥匙（端点用不同 PSK 时不能串）。 */
    @Test
    public void differentPsksDeriveDifferentKeys() throws Exception {
        KcpAead first = KcpSessionKeys.derive(KcpAead.fromHex(KEY_HEX, 1, "test"), TICKET_A);
        KcpAead second = KcpSessionKeys.derive(KcpAead.fromHex(
                "ffeeddccbbaa99887766554433221100ffeeddccbbaa99887766554433221100", 1, "test"),
                TICKET_A);

        byte[] plaintext = "same-ticket".getBytes(StandardCharsets.UTF_8);
        byte[] ciphertext = first.encrypt(plaintext, 0, plaintext.length, first.newOutbound());
        try {
            second.decrypt(ciphertext, 0, ciphertext.length);
            fail("不同 PSK 派生出的钥匙不能互相解开");
        } catch (AEADBadTagException expected) {
            // 预期
        }
    }

    /** 派生的 keyId 不能等于 PSK 的 keyId（否则服务端会把会话密钥当成 PSK）。 */
    @Test
    public void derivedKeyIdDiffersFromPskKeyId() {
        for (int pskKeyId = 1; pskKeyId <= 5; pskKeyId++) {
            KcpAead psk = KcpAead.fromHex(KEY_HEX, pskKeyId, "test");
            KcpAead derived = KcpSessionKeys.derive(psk, TICKET_A);
            assertNotEquals("派生 keyId 不能等于 PSK keyId=" + pskKeyId,
                    pskKeyId, derived.keyId());
            assertTrue("派生 keyId 必须为正数", derived.keyId() > 0);
        }
    }

    /** 凭证长度不对 → 明确的参数错误（不是数组越界）。 */
    @Test
    public void wrongTicketLengthIsRejected() {
        KcpAead psk = KcpAead.fromHex(KEY_HEX, 1, "test");
        try {
            KcpSessionKeys.derive(psk, new byte[15]);
            fail("15 字节凭证必须被拒绝");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("16"));
        }
        try {
            KcpSessionKeys.derive(psk, null);
            fail("null 凭证必须被拒绝");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("16") || e.getMessage().contains("null"));
        }
    }

    /** 派生是确定性的（同一输入必须得到同一结果，否则服务端重启后老会话全废）。 */
    @Test
    public void derivationIsDeterministic() {
        KcpAead psk = KcpAead.fromHex(KEY_HEX, 1, "test");
        assertEquals(KcpSessionKeys.derive(psk, TICKET_A).keyId(),
                KcpSessionKeys.derive(psk, TICKET_A).keyId());
    }

    private static byte[] ticket(byte fill) {
        byte[] ticket = new byte[KcpSessionKeys.TICKET_BYTES];
        java.util.Arrays.fill(ticket, fill);
        return ticket;
    }
}
