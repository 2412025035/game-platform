package com.zyd.game.loginserver.account;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.zyd.game.rpc.account.AccountCalls;
import com.zyd.game.rpc.account.AccountResolveCodec;
import com.zyd.game.rpc.account.AccountResolveReply;
import com.zyd.game.rpc.account.AccountResolveRequest;
import com.zyd.game.rpc.account.UserResolveCodec;
import com.zyd.game.rpc.account.UserResolveReply;
import com.zyd.game.rpc.account.UserResolveRequest;
import com.zyd.game.rpc.account.UserRoleSummary;
import com.zyd.game.rpc.account.UserRolesContract;
import com.zyd.game.rpc.account.UserRolesReply;
import com.zyd.game.rpc.account.UserRolesRequest;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.peer.PeerStatus;
import com.zyd.game.rpc.peer.contract.PeerBindings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 出站账号客户端的失败语义：连不上要抛（不是返回 0），拒绝要带原因。
 *
 * <p>用未监听的端口制造「连不上」，不依赖任何外部服务；成功路径由环回 gRPC
 * 与共享 codec 用例覆盖。连不上时必须失败，因为把故障伪装成成功会返回错误身份。
 */
class PeerAccountServiceTest {

    @Test
    void unreachablePeerThrowsInsteadOfReturningZero() {
        // 端口 1 在本机不可能有服务；deadline 短，避免用例变慢。
        PeerAccountService service = new PeerAccountService("127.0.0.1", 1, 500, "");

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> service.resolveOrCreateAccount("sdk", 0, "openid-1"),
                "连不上时必须抛异常，不能返回 0 号账号");
        assertTrue(error.getMessage().contains("连不上用户所有者"));
    }

    @Test
    void rejectsMalformedPeerAddress() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new PeerAccountService("", 1, 500, ""));
        assertTrue(error.getMessage().contains("host"));
    }

    @Test
    void userResolutionCanBeSentToAnotherOwnerPeer() throws Exception {
        AtomicInteger defaultCalls = new AtomicInteger();
        AtomicInteger routedCalls = new AtomicInteger();
        RpcServer defaultServer = userServer(18, defaultCalls);
        RpcServer routedServer = userServer(20, routedCalls);
        try {
            PeerAccountService service = new PeerAccountService(
                    "127.0.0.1", defaultServer.port(), 2_000, "");
            UserResolveRequest request = new UserResolveRequest(100, 17, "", "", "");

            assertEquals(18, service.resolveOrCreateUser(request, null).zoneId());
            String routedAddress = "127.0.0.1:" + routedServer.port();
            UserResolveReply reply = service.resolveOrCreateUser(request, routedAddress);

            assertEquals(20, reply.zoneId());
            assertEquals(1, defaultCalls.get());
            assertEquals(1, routedCalls.get());
        } finally {
            defaultServer.close();
            routedServer.close();
        }
    }

    @Test
    void roleListUsesDefaultAccountOwnerAndSharedCodec() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(UserRolesContract.class,
                request -> {
                    assertEquals(100L, request.accountId());
                    calls.incrementAndGet();
                    return new UserRolesReply(List.of(
                            new UserRoleSummary(17, 7001L, 1234L, true, null),
                            new UserRoleSummary(18, 7002L, 0L, false, null)));
                }, AccountCalls.userRolesCodecs());
        RpcServer server = RpcServer.start(0, new PeerCallServer(handlers).bind());
        try {
            PeerAccountService service = new PeerAccountService(
                    "127.0.0.1", server.port(), 2_000, "");

            UserRolesReply reply = service.listRoles(new UserRolesRequest(100L));

            assertEquals(1, calls.get());
            assertEquals(2, reply.roles().size());
            assertEquals(new UserRoleSummary(17, 7001L, 1234L, true, null), reply.roles().get(0));
            assertEquals(new UserRoleSummary(18, 7002L, 0L, false, null), reply.roles().get(1));
        } finally {
            server.close();
        }
    }

    private static RpcServer userServer(int zoneId, AtomicInteger calls) throws Exception {
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(
                com.zyd.game.rpc.account.UserResolveContract.class,
                request -> {
                    calls.incrementAndGet();
                    return UserResolveReply.ok(7, false, zoneId, zoneId, "127.0.0.1:60201");
                }, AccountCalls.userCodecs());
        return RpcServer.start(0, new PeerCallServer(handlers).bind());
    }

    @Test
    void replyPayloadsDecodeThroughTheSameCodecsAsTheServer() {
        // 守卫：客户端解出来的字段与服务端编码的一致（线格式是两侧共享的那份代码）。
        AccountResolveCodec account = new AccountResolveCodec();
        UserResolveCodec user = new UserResolveCodec();

        PeerCallReply ok = new PeerCallReply(PeerStatus.OK, "",
                account.encodeReply(new AccountResolveReply(9, true, true, true)), "", Map.of());
        AccountResolveReply accountReply = (AccountResolveReply) account.decodeReply(ok.payload());
        assertEquals(9, accountReply.accountId());
        assertTrue(accountReply.hadAuth());
        assertTrue(accountReply.adult());

        PeerCallReply userOk = new PeerCallReply(PeerStatus.OK, "",
                user.encodeReply(UserResolveReply.ok(7, false, 18, 33, "127.0.0.1:60201")), "", Map.of());
        assertEquals(33, ((UserResolveReply) user.decodeReply(userOk.payload())).zoneUnitId());

        assertEquals(new UserResolveRequest(1, 2, "d", "os", "v"), user.decodeRequest(
                user.encodeRequest(new Object[] {new UserResolveRequest(1, 2, "d", "os", "v")}))[0]);
        assertEquals(new AccountResolveRequest("sdk", 0, "x"), account.decodeRequest(
                account.encodeRequest(new Object[] {new AccountResolveRequest("sdk", 0, "x")}))[0]);
    }
}
