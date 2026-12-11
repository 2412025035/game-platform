package com.zyd.game.rpc.account;

import java.util.Arrays;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 账号 / 用户解析的线格式守卫：往返一致、截断与伪造长度被拒绝、版本不匹配报错。
 *
 * <p>线格式是两侧共享的契约，所以错误路径与正确路径一样重要：
 * 「解码端信任长度前缀」是这类协议最常见的内存分配漏洞。
 */
public class AccountCodecsTest {

    private final AccountResolveCodec account = new AccountResolveCodec();
    private final UserResolveCodec user = new UserResolveCodec();

    @Test
    public void accountRequestRoundTrips() {
        byte[] payload = account.encodeRequest(new Object[] {new AccountResolveRequest("sdk", 0, "openid-1")});

        Object[] decoded = account.decodeRequest(payload);

        assertArrayEquals(new Object[] {new AccountResolveRequest("sdk", 0, "openid-1")}, decoded);
    }

    @Test
    public void accountReplyRoundTrips() {
        byte[] payload = account.encodeReply(new AccountResolveReply(42, true));

        assertEquals(new AccountResolveReply(42, true), account.decodeReply(payload));
        assertEquals(new AccountResolveReply(42, false),
                account.decodeReply(account.encodeReply(new AccountResolveReply(42, false))));
    }

    @Test
    public void userRequestRoundTrips() {
        byte[] payload = user.encodeRequest(new Object[] {new UserResolveRequest(100, 3)});

        assertEquals(new UserResolveRequest(100, 3), user.decodeRequest(payload)[0]);
    }

    @Test
    public void userReplyRoundTrips() {
        byte[] payload = user.encodeReply(new UserResolveReply(7, true, 3, 33));

        assertEquals(new UserResolveReply(7, true, 3, 33), user.decodeReply(payload));
    }

    @Test
    public void truncatedPayloadIsRejected() {
        byte[] full = account.encodeRequest(new Object[] {new AccountResolveRequest("sdk", 0, "openid-1")});

        assertThrows(IllegalArgumentException.class,
                () -> account.decodeRequest(Arrays.copyOf(full, full.length - 2)));
    }

    @Test
    public void forgedLengthIsRejectedBeforeAllocating() {
        byte[] payload = user.encodeReply(new UserResolveReply(7, true, 3, 33));
        // 版本 + userId + created + zoneId + zoneUnitId = 1 + 8 + 1 + 4 + 4 = 18
        assertEquals(18, payload.length);

        // 请求侧：把 platform 的长度改成一个巨大的值。
        byte[] request = account.encodeRequest(new Object[] {new AccountResolveRequest("sdk", 0, "x")});
        request[1] = 0x7f;
        request[2] = (byte) 0xff;
        request[3] = (byte) 0xff;
        request[4] = (byte) 0xff;

        assertThrows(IllegalArgumentException.class, () -> account.decodeRequest(request));
    }

    @Test
    public void versionMismatchIsRejected() {
        byte[] payload = user.encodeRequest(new Object[] {new UserResolveRequest(1, 1)});
        payload[0] = 99;

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> user.decodeRequest(payload));
        assertTrue(error.getMessage().contains("版本"));
    }

    @Test
    public void trailingBytesAreRejected() {
        byte[] payload = user.encodeReply(new UserResolveReply(7, true, 3, 33));
        byte[] longer = Arrays.copyOf(payload, payload.length + 1);

        assertThrows(IllegalArgumentException.class, () -> user.decodeReply(longer));
    }

    @Test
    public void operationNamesAreDerivedNotHandwritten() {
        assertEquals("account.resolveOrCreate", AccountCalls.OPERATION_ACCOUNT);
        assertEquals("user.resolveOrCreate", AccountCalls.OPERATION_USER);
        assertEquals("account.authIdCard", AccountCalls.OPERATION_AUTH_ID_CARD);
    }

    @Test
    public void authIdCardRoundTrips() {
        AuthIdCardCodec codec = new AuthIdCardCodec();
        byte[] request = codec.encodeRequest(new Object[] {new AuthIdCardRequest(9, "张三", "110101199001011234")});
        assertEquals(new AuthIdCardRequest(9, "张三", "110101199001011234"), codec.decodeRequest(request)[0]);

        byte[] reply = codec.encodeReply(new AuthIdCardReply(AuthIdCardOutcome.ALREADY_AUTHENTICATED, false));
        assertEquals(new AuthIdCardReply(AuthIdCardOutcome.ALREADY_AUTHENTICATED, false), codec.decodeReply(reply));
    }

    @Test
    public void authIdCardRejectsUndefinedOutcome() {
        AuthIdCardCodec codec = new AuthIdCardCodec();
        byte[] reply = codec.encodeReply(new AuthIdCardReply(AuthIdCardOutcome.OK, true));
        // 版本(1) + outcome(4) + adult(1)；把 outcome 改成未定义的值。
        reply[1] = 0;
        reply[2] = 0;
        reply[3] = 0;
        reply[4] = 99;

        assertThrows(IllegalArgumentException.class, () -> codec.decodeReply(reply));
    }

    @Test
    public void authIdCardRejectsForgedLength() {
        AuthIdCardCodec codec = new AuthIdCardCodec();
        byte[] request = codec.encodeRequest(new Object[] {new AuthIdCardRequest(9, "a", "b")});
        // 版本(1) + accountId(8) 之后是 name 的长度前缀。
        request[9] = 0x7f;
        request[10] = (byte) 0xff;
        request[11] = (byte) 0xff;
        request[12] = (byte) 0xff;

        assertThrows(IllegalArgumentException.class, () -> codec.decodeRequest(request));
    }

    @Test
    public void authIdCardErrorMessagesNeverContainSensitiveValues() {
        AuthIdCardCodec codec = new AuthIdCardCodec();
        String name = "张三丰";
        String idCard = "110101199001011234";
        byte[] request = codec.encodeRequest(new Object[] {new AuthIdCardRequest(9, name, idCard)});
        // 截断请求，触发异常消息。
        byte[] truncated = Arrays.copyOf(request, request.length - 3);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> codec.decodeRequest(truncated));
        assertFalse(error.getMessage().contains(name));
        assertFalse(error.getMessage().contains(idCard));
    }

    @Test
    public void createdFlagMustBeZeroOrOne() {
        byte[] payload = user.encodeReply(new UserResolveReply(7, true, 3, 33));
        payload[9] = 2;

        assertThrows(IllegalArgumentException.class, () -> user.decodeReply(payload));
    }

    @Test
    public void emptyPayloadIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> account.decodeRequest(new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> account.decodeReply(new byte[0]));
    }

    @Test
    public void wrongArgumentTypeIsRejected() {
        try {
            account.encodeRequest(new Object[] {"not-a-request"});
            fail("错误参数类型必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("AccountResolveRequest"));
        }
    }
}
