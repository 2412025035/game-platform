package com.zyd.game.loginserver.account;

import java.util.Map;

import com.zyd.game.rpc.account.AccountCalls;
import com.zyd.game.rpc.account.AccountResolveCodec;
import com.zyd.game.rpc.account.AccountResolveReply;
import com.zyd.game.rpc.account.AccountResolveRequest;
import com.zyd.game.rpc.account.AuthIdCardCodec;
import com.zyd.game.rpc.account.AuthIdCardReply;
import com.zyd.game.rpc.account.AuthIdCardRequest;
import com.zyd.game.rpc.account.UserResolveCodec;
import com.zyd.game.rpc.account.UserResolveReply;
import com.zyd.game.rpc.account.UserResolveRequest;
import com.zyd.game.rpc.account.UserRolesCodec;
import com.zyd.game.rpc.account.UserRolesReply;
import com.zyd.game.rpc.account.UserRolesRequest;
import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;

/**
 * {@link AccountService} 的互调实现：经 {@code server-rpc} 契约请求用户所有者（游戏服）。
 *
 * <p><b>每次调用新建客户端、用完关闭</b>：与 GM 的出站调用一致。登录是低频动作，
 * 常驻连接换不到什么，却会多一个「对端重启后连接失效」的状态要维护。
 *
 * <p><b>不重试</b>：契约本身幂等，但重试会把「对端慢」放大成「页面转圈更久」。
 * 失败时把原因报上去，由客户端重新发起一次完整登录（那会重新走鉴权，语义更清楚）。
 *
 * <p><b>失败必须抛</b>：连不上、超时、对端拒绝都不能折成「0 号账号」。
 * 调用方（控制器）把 {@link IllegalStateException} 折成 503。
 *
 * <p><b>并发</b>：无状态（每次调用自建客户端），可被并发使用。
 */
public final class PeerAccountService implements AccountService, IdCardService {

    private final PeerAddress defaultAddress;
    private final long deadlineMs;
    private final String token;

    private final AccountResolveCodec accountCodec = new AccountResolveCodec();
    private final UserResolveCodec userCodec = new UserResolveCodec();
    private final UserRolesCodec rolesCodec = new UserRolesCodec();
    private final AuthIdCardCodec authIdCardCodec = new AuthIdCardCodec();

    /**
     * @param host       游戏服地址
     * @param port       互调端口
     * @param deadlineMs 单次调用超时（必须为正）
     * @param token      出站口令；空串 = 不带（对端配了口令时会拒绝）
     */
    public PeerAccountService(String host, int port, long deadlineMs, String token) {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("host 不能为空");
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("port 非法：" + port);
        }
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("deadlineMs 必须为正：" + deadlineMs);
        }
        this.defaultAddress = new PeerAddress(host, port);
        this.deadlineMs = deadlineMs;
        this.token = token == null ? "" : token.trim();
    }

    @Override
    public AccountResolveReply resolveOrCreateAccount(String platform, int channelId, String thirdAccount) {
        byte[] request = accountCodec.encodeRequest(new Object[] {
                new AccountResolveRequest(platform, channelId, thirdAccount)});
        PeerCallReply reply = call(AccountCalls.OPERATION_ACCOUNT, request);
        try {
            return (AccountResolveReply) accountCodec.decodeReply(reply.payload());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("账号契约应答格式非法（两端版本是否一致？）", e);
        }
    }

    @Override
    public UserResolveReply resolveOrCreateUser(UserResolveRequest request) {
        return resolveOrCreateUser(request, null);
    }

    @Override
    public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
        PeerAddress target = peer == null || peer.isBlank() ? defaultAddress : parseAddress(peer);
        byte[] payload = userCodec.encodeRequest(new Object[] {request});
        PeerCallReply reply = call(target, AccountCalls.OPERATION_USER, payload);
        try {
            return (UserResolveReply) userCodec.decodeReply(reply.payload());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("用户契约应答格式非法（两端版本是否一致？）", e);
        }
    }

    @Override
    public UserRolesReply listRoles(long accountId) {
        return listRoles(new UserRolesRequest(accountId));
    }

    @Override
    public UserRolesReply listRoles(UserRolesRequest request) {
        byte[] payload = rolesCodec.encodeRequest(new Object[] {request.normalized()});
        PeerCallReply reply = call(AccountCalls.OPERATION_USER_ROLES, payload);
        try {
            return (UserRolesReply) rolesCodec.decodeReply(reply.payload());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("角色列表契约应答格式非法（两端版本是否一致？）", e);
        }
    }

    @Override
    public AuthIdCardReply auth(AuthIdCardRequest request) {
        byte[] payload = authIdCardCodec.encodeRequest(new Object[] {request});
        PeerCallReply reply = call(AccountCalls.OPERATION_AUTH_ID_CARD, payload);
        try {
            return (AuthIdCardReply) authIdCardCodec.decodeReply(reply.payload());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("实名契约应答格式非法（两端版本是否一致？）", e);
        }
    }

    private PeerCallReply call(String operation, byte[] request) {
        return call(defaultAddress, operation, request);
    }

    private PeerCallReply call(PeerAddress target, String operation, byte[] request) {
        Map<String, String> context = token.isEmpty() ? Map.of() : Map.of("token", token);
        PeerCallReply reply;
        try (PeerCallClient client = PeerCallClient.connect(target.host(), target.port(), deadlineMs)) {
            reply = client.call(operation, context, request);
        } catch (Exception e) {
            throw new IllegalStateException("连不上用户所有者 " + target.host() + ":" + target.port()
                    + "（" + e.getMessage() + "）", e);
        }
        if (!reply.ok()) {
            throw new IllegalStateException("对端拒绝 " + operation + "：" + reply.status() + " "
                    + reply.reason() + " " + reply.message());
        }
        return reply;
    }

    private static PeerAddress parseAddress(String value) {
        String address = value.trim();
        int colon = address.lastIndexOf(':');
        if (colon <= 0 || colon == address.length() - 1) {
            throw new IllegalStateException("区服目录的 peer 不是合法 host:port：" + value);
        }
        try {
            int port = Integer.parseInt(address.substring(colon + 1));
            if (port <= 0 || port > 65535) {
                throw new NumberFormatException("port out of range");
            }
            return new PeerAddress(address.substring(0, colon), port);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("区服目录的 peer 端口非法：" + value, e);
        }
    }

    private record PeerAddress(String host, int port) {
        private PeerAddress {
            if (host == null || host.isBlank() || port <= 0 || port > 65535) {
                throw new IllegalArgumentException("非法 peer 地址：" + host + ":" + port);
            }
        }
    }
}
