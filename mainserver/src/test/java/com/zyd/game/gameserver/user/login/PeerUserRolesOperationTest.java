package com.zyd.game.gameserver.user.login;

import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.gameserver.peer.TokenGuard;
import com.zyd.game.gameserver.user.AccountDAO;
import com.zyd.game.gameserver.user.UserData;
import com.zyd.game.rpc.account.AccountCalls;
import com.zyd.game.rpc.account.UserRoleSummary;
import com.zyd.game.rpc.account.UserRolesReply;
import com.zyd.game.rpc.account.UserRolesRequest;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class PeerUserRolesOperationTest {

    private static final long ACCOUNT = 100L;

    @Test
    public void operationBindsUnderDerivedName() {
        Map<String, PeerCallHandler> handlers = PeerUserRolesOperation.bind("");
        assertTrue(handlers.containsKey(AccountCalls.OPERATION_USER_ROLES));
    }

    @Test
    public void tokenGuardRejectsWrongTokenBeforeDecodingRequest() {
        Map<String, PeerCallHandler> handlers = PeerUserRolesOperation.bind("secret");
        PeerCall call = new PeerCall(AccountCalls.OPERATION_USER_ROLES,
                Map.of(TokenGuard.CONTEXT_KEY, "wrong"), new byte[0]);

        PeerCallRejectedException error = assertThrows(PeerCallRejectedException.class,
                () -> handlers.get(AccountCalls.OPERATION_USER_ROLES).handle(call));

        assertEquals(TokenGuard.REASON_BAD_TOKEN, error.reason());
    }

    @Test
    public void returnsAllMappingsAndMarksMissingUserData() {
        PeerUserRolesOperation.ResolveService service = new PeerUserRolesOperation.ResolveService(
                account -> List.of(mapping(17, 7001), mapping(18, 7002)),
                ids -> {
                    assertEquals(List.of(7001L, 7002L), ids);
                    return List.of(userData(7001, 17, ACCOUNT, 1234L));
                });

        UserRolesReply reply = service.listRoles(new UserRolesRequest(ACCOUNT));

        assertEquals(List.of(
                new UserRoleSummary(17, 7001, 1234L, true, null),
                new UserRoleSummary(18, 7002, 0L, false, null)), reply.roles());
    }

    @Test
    public void filtersByOriginalZoneAndCaseSensitiveRoleNameBeforeReturning() {
        long[] loadedByUserData = {0};
        long[] loadedByNames = {0};
        java.util.concurrent.atomic.AtomicReference<List<Long>> nameQueryIds =
                new java.util.concurrent.atomic.AtomicReference<>();
        PeerUserRolesOperation.ResolveService service = new PeerUserRolesOperation.ResolveService(
                account -> List.of(mapping(17, 7001), mapping(17, 7003), mapping(18, 7002)),
                ids -> {
                    loadedByUserData[0] = ids.size();
                    return List.of(userData(7001, 17, ACCOUNT, 1234L),
                            userData(7003, 17, ACCOUNT, 0L));
                },
                ids -> {
                    loadedByNames[0] = ids.size();
                    nameQueryIds.set(ids);
                    return Map.of(7001L, "Cloud云长", 7003L, "张飞翼德");
                });

        UserRolesReply reply = service.listRoles(new UserRolesRequest(ACCOUNT, "云长", 17));

        assertEquals(1, reply.roles().size());
        assertEquals(new UserRoleSummary(17, 7001, 1234L, true, "Cloud云长"), reply.roles().get(0));
        assertEquals("区服过滤后只应加载本区服用户", 2, loadedByUserData[0]);
        assertEquals(2, loadedByNames[0]);
        assertEquals(List.of(7001L, 7003L), nameQueryIds.get());

        UserRolesReply caseSensitive = service.listRoles(new UserRolesRequest(ACCOUNT, "cloud", 0));
        assertTrue("名称匹配必须区分大小写", caseSensitive.roles().isEmpty());
        assertEquals(1, service.listRoles(new UserRolesRequest(ACCOUNT, "Cloud", 0)).roles().size());
    }

    @Test
    public void missingMajestyDoesNotMatchNameButRemainsVisibleWithoutFilter() {
        PeerUserRolesOperation.ResolveService service = new PeerUserRolesOperation.ResolveService(
                account -> List.of(mapping(17, 7001)),
                ids -> List.of(userData(7001, 17, ACCOUNT, 0L)),
                ids -> Map.of());

        assertTrue(service.listRoles(new UserRolesRequest(ACCOUNT, "云长", 0)).roles().isEmpty());
        UserRolesReply all = service.listRoles(new UserRolesRequest(ACCOUNT));
        assertEquals(1, all.roles().size());
        assertEquals(null, all.roles().get(0).roleName());
    }

    @Test
    public void emptyZoneFilterSkipsUserAndNameQueries() {
        boolean[] queried = {false};
        PeerUserRolesOperation.ResolveService service = new PeerUserRolesOperation.ResolveService(
                account -> List.of(mapping(17, 7001)),
                ids -> List.of(),
                ids -> {
                    queried[0] = true;
                    return Map.of();
                });

        UserRolesReply reply = service.listRoles(new UserRolesRequest(ACCOUNT, "云长", 18));

        assertTrue(reply.roles().isEmpty());
        assertFalse(queried[0]);
    }

    @Test
    public void registrationTimeIsNotReportedAsLatestLogin() {
        PeerUserRolesOperation.ResolveService service = new PeerUserRolesOperation.ResolveService(
                account -> List.of(mapping(17, 7001)),
                ids -> List.of(userData(7001, 17, ACCOUNT, 0L)));

        UserRoleSummary role = service.listRoles(new UserRolesRequest(ACCOUNT)).roles().get(0);

        assertEquals(0L, role.lastLoginTimeMs());
        assertTrue(role.dataAvailable());
    }

    @Test
    public void mismatchedAccountOrZoneFailsLoudlyEvenWhenNameWouldFilterOut() {
        PeerUserRolesOperation.ResolveService wrongAccount = new PeerUserRolesOperation.ResolveService(
                account -> List.of(mapping(17, 7001)),
                ids -> List.of(userData(7001, 17, 999, 0L)));
        assertThrows(IllegalStateException.class,
                () -> wrongAccount.listRoles(new UserRolesRequest(ACCOUNT)));

        PeerUserRolesOperation.ResolveService wrongZone = new PeerUserRolesOperation.ResolveService(
                account -> List.of(mapping(17, 7001)),
                ids -> List.of(userData(7001, 18, ACCOUNT, 0L)));
        assertThrows(IllegalStateException.class,
                () -> wrongZone.listRoles(new UserRolesRequest(ACCOUNT)));
    }

    @Test
    public void emptyMappingReturnsEmptyListWithoutQueryingUserData() {
        boolean[] queried = {false};
        PeerUserRolesOperation.ResolveService service = new PeerUserRolesOperation.ResolveService(
                account -> List.of(), ids -> {
                    queried[0] = true;
                    return List.of();
                });

        UserRolesReply reply = service.listRoles(new UserRolesRequest(ACCOUNT));

        assertTrue(reply.roles().isEmpty());
        assertFalse(queried[0]);
    }

    private static AccountDAO.ZoneIdUserId mapping(int zoneId, long userId) {
        return new AccountDAO.ZoneIdUserId(zoneId, userId);
    }

    private static UserData userData(long userId, int zoneId, long accountId, long loginTime) {
        return new UserData(userId, new Date(1000L), accountId, "", "0", 0, 0, zoneId,
                loginTime > 0 ? new Date(loginTime) : null, null, "", 0, false, false, "", "");
    }
}
