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
                new UserRoleSummary(17, 7001, 1234L, true),
                new UserRoleSummary(18, 7002, 0L, false)), reply.roles());
    }

    @Test
    public void mismatchedAccountOrZoneFailsLoudly() {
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
