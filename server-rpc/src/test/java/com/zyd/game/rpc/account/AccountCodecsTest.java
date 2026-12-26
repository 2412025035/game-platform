package com.zyd.game.rpc.account;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

/**
 * 账号 / 用户解析线格式守卫：往返、截断、伪造长度、版本与尾部字节。
 */
public class AccountCodecsTest {

    private final AccountResolveCodec account = new AccountResolveCodec();
    private final UserResolveCodec user = new UserResolveCodec();
    private final UserRolesCodec roles = new UserRolesCodec();

    private static AccountResolveReply accountReply(boolean created) {
        return new AccountResolveReply(42, created, true, false);
    }

    private static UserResolveReply userReply() {
        return UserResolveReply.ok(7, true, 18, 33, "127.0.0.1:60201");
    }

    @Test
    public void accountRequestRoundTrips() {
        byte[] payload = account.encodeRequest(new Object[] {new AccountResolveRequest("sdk", 0, "openid-1")});
        assertArrayEquals(new Object[] {new AccountResolveRequest("sdk", 0, "openid-1")},
                account.decodeRequest(payload));
    }

    @Test
    public void accountReplyRoundTripsWithAuthState() {
        assertEquals(accountReply(true), account.decodeReply(account.encodeReply(accountReply(true))));
        assertEquals(accountReply(false), account.decodeReply(account.encodeReply(accountReply(false))));
    }

    @Test
    public void userRequestRoundTripsWithDeviceFields() {
        UserResolveRequest request = new UserResolveRequest(100, 18, "device-1", "windows", "1.0");
        byte[] payload = user.encodeRequest(new Object[] {request});
        assertEquals(request, user.decodeRequest(payload)[0]);
    }

    @Test
    public void userReplyRoundTripsEffectiveZoneAndAddress() {
        assertEquals(userReply(), user.decodeReply(user.encodeReply(userReply())));
        UserResolveReply rejected = UserResolveReply.rejected(UserResolveOutcome.ZONE_FULL);
        assertEquals(rejected, user.decodeReply(user.encodeReply(rejected)));
        UserResolveReply registerLimit = UserResolveReply.rejected(UserResolveOutcome.ZONE_REGISTER_LIMIT);
        assertEquals(registerLimit, user.decodeReply(user.encodeReply(registerLimit)));
        assertEquals(7, UserResolveOutcome.ZONE_REGISTER_LIMIT.wireId());
    }

    @Test
    public void roleListRoundTripsFiltersAndRoleNames() {
        UserRolesRequest request = new UserRolesRequest(100, " 云长 ", 17).normalized();
        assertArrayEquals(new Object[] {new UserRolesRequest(100, "云长", 17)},
                roles.decodeRequest(roles.encodeRequest(new Object[] {request})));
        UserRolesReply reply = new UserRolesReply(Arrays.asList(
                new UserRoleSummary(17, 70000000001L, 123456789L, true, "云长"),
                new UserRoleSummary(18, 70000000002L, 0L, false, null)));
        assertEquals(reply, roles.decodeReply(roles.encodeReply(reply)));

        UserRolesRequest all = new UserRolesRequest(100);
        assertArrayEquals(new Object[] {all}, roles.decodeRequest(roles.encodeRequest(new Object[] {all})));
    }

    @Test
    public void roleListRejectsV1InsteadOfIgnoringFilters() {
        byte[] payload = roles.encodeRequest(new Object[] {new UserRolesRequest(100, "云长", 17)});
        payload[0] = 1;
        assertThrows(IllegalArgumentException.class, () -> roles.decodeRequest(payload));

        byte[] reply = roles.encodeReply(new UserRolesReply(java.util.List.of()));
        reply[0] = 1;
        assertThrows(IllegalArgumentException.class, () -> roles.decodeReply(reply));
    }

    @Test
    public void roleListRejectsOverlongNameAndInvalidZone() {
        assertThrows(IllegalArgumentException.class,
                () -> new UserRolesRequest(100, "角".repeat(25), 0));
        assertThrows(IllegalArgumentException.class, () -> new UserRolesRequest(100, null, -1));
    }

    @Test
    public void roleListRejectsForgedCountAndTrailingBytes() {
        byte[] reply = roles.encodeReply(new UserRolesReply(java.util.List.of()));
        reply[1] = 0x7f;
        reply[2] = 0x7f;
        reply[3] = 0x7f;
        reply[4] = 0x7f;
        assertThrows(IllegalArgumentException.class, () -> roles.decodeReply(reply));

        byte[] valid = roles.encodeReply(new UserRolesReply(java.util.List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> roles.decodeReply(Arrays.copyOf(valid, valid.length + 1)));
    }

    @Test
    public void truncatedPayloadIsRejected() {
        byte[] full = account.encodeRequest(new Object[] {new AccountResolveRequest("sdk", 0, "openid-1")});
        assertThrows(IllegalArgumentException.class,
                () -> account.decodeRequest(Arrays.copyOf(full, full.length - 2)));
    }

    @Test
    public void forgedLengthIsRejectedBeforeAllocating() {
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
        byte[] longer = Arrays.copyOf(user.encodeReply(userReply()), user.encodeReply(userReply()).length + 1);
        assertThrows(IllegalArgumentException.class, () -> user.decodeReply(longer));
    }

    @Test
    public void operationNamesAreDerivedNotHandwritten() {
        assertEquals("account.resolveOrCreate", AccountCalls.OPERATION_ACCOUNT);
        assertEquals("user.resolveOrCreate", AccountCalls.OPERATION_USER);
        assertEquals("user.listRoles", AccountCalls.OPERATION_USER_ROLES);
        assertEquals("account.authIdCard", AccountCalls.OPERATION_AUTH_ID_CARD);
    }

    @Test
    public void authIdCardRoundTrips() {
        AuthIdCardCodec codec = new AuthIdCardCodec();
        byte[] request = codec.encodeRequest(new Object[] {new AuthIdCardRequest(9, "张三", "110101199001011234")});
        assertEquals(new AuthIdCardRequest(9, "张三", "110101199001011234"), codec.decodeRequest(request)[0]);
        AuthIdCardReply reply = new AuthIdCardReply(AuthIdCardOutcome.ALREADY_AUTHENTICATED, false);
        assertEquals(reply, codec.decodeReply(codec.encodeReply(reply)));
    }

    @Test
    public void authIdCardRejectsUndefinedOutcome() {
        AuthIdCardCodec codec = new AuthIdCardCodec();
        byte[] reply = codec.encodeReply(new AuthIdCardReply(AuthIdCardOutcome.OK, true));
        reply[1] = 0;
        reply[2] = 0;
        reply[3] = 0;
        reply[4] = 99;
        assertThrows(IllegalArgumentException.class, () -> codec.decodeReply(reply));
    }

    @Test
    public void authIdCardErrorMessagesNeverContainSensitiveValues() {
        AuthIdCardCodec codec = new AuthIdCardCodec();
        String name = "张三丰";
        String idCard = "110101199001011234";
        byte[] request = codec.encodeRequest(new Object[] {new AuthIdCardRequest(9, name, idCard)});
        byte[] truncated = Arrays.copyOf(request, request.length - 3);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> codec.decodeRequest(truncated));
        assertFalse(error.getMessage().contains(name));
        assertFalse(error.getMessage().contains(idCard));
    }

    @Test
    public void invalidOutcomeAndCreatedFlagAreRejected() {
        byte[] payload = user.encodeReply(userReply());
        // version(1) + outcome(4) + userId(8)，created 下标 13。
        payload[13] = 2;
        assertThrows(IllegalArgumentException.class, () -> user.decodeReply(payload));

        byte[] badOutcome = user.encodeReply(userReply());
        badOutcome[4] = 99;
        assertThrows(IllegalArgumentException.class, () -> user.decodeReply(badOutcome));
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
