package com.zyd.game.gameserver.user.login;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.gameserver.peer.PeerOperations;
import com.zyd.game.gameserver.user.AccountDAO;
import com.zyd.game.gameserver.user.UserDAO;
import com.zyd.game.gameserver.user.UserData;
import com.zyd.game.rpc.account.AccountCalls;
import com.zyd.game.rpc.account.UserRoleSummary;
import com.zyd.game.rpc.account.UserRolesContract;
import com.zyd.game.rpc.account.UserRolesReply;
import com.zyd.game.rpc.account.UserRolesRequest;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.contract.PeerBindings;

/** {@code user.listRoles}：从账号分片读全部 mapping，再按 userId 分片批量读角色摘要。 */
public final class PeerUserRolesOperation {

    public static final String OPERATION = AccountCalls.OPERATION_USER_ROLES;

    private PeerUserRolesOperation() {
    }

    public static void register(String expectedToken) {
        for (Map.Entry<String, PeerCallHandler> entry : bind(expectedToken).entrySet()) {
            PeerOperations.register(entry.getKey(), entry.getValue());
        }
    }

    static Map<String, PeerCallHandler> bind(String expectedToken) {
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(UserRolesContract.class,
                new ResolveService(), AccountCalls.userRolesCodecs());
        String token = expectedToken == null ? "" : expectedToken.trim();
        if (token.isEmpty()) {
            return handlers;
        }
        Map<String, PeerCallHandler> guarded = new LinkedHashMap<>();
        for (Map.Entry<String, PeerCallHandler> entry : handlers.entrySet()) {
            PeerCallHandler delegate = entry.getValue();
            guarded.put(entry.getKey(), call -> {
                if (!token.equals(call.contextOrEmpty("token"))) {
                    throw new PeerCallRejectedException("BAD_TOKEN",
                            "口令不匹配：user.listRoles 只接受配置里 token 一致的对端");
                }
                return delegate.handle(call);
            });
        }
        return guarded;
    }

    @FunctionalInterface
    interface MappingLoader {
        List<AccountDAO.ZoneIdUserId> load(long accountId);
    }

    @FunctionalInterface
    interface UserDataLoader {
        List<UserData> load(List<Long> userIds);
    }

    static final class ResolveService implements UserRolesContract {

        private final MappingLoader mappingLoader;
        private final UserDataLoader userDataLoader;

        ResolveService() {
            this(AccountDAO::selectAllZoneIdUserIdByAccount,
                    ids -> UserDAO.selectUserDatas(UserDAO.userDataCatalog(), ids));
        }

        ResolveService(MappingLoader mappingLoader, UserDataLoader userDataLoader) {
            this.mappingLoader = mappingLoader;
            this.userDataLoader = userDataLoader;
        }

        @Override
        public UserRolesReply listRoles(UserRolesRequest request) {
            if (request == null || request.accountId() <= 0) {
                throw new PeerCallRejectedException("BAD_REQUEST", "角色查询缺少合法 accountId");
            }
            List<AccountDAO.ZoneIdUserId> mappings = mappingLoader.load(request.accountId());
            if (mappings.size() > UserRolesReply.MAX_ROLES) {
                throw new IllegalStateException("账号角色映射超过上限：accountId=" + request.accountId()
                        + " count=" + mappings.size());
            }
            if (mappings.isEmpty()) {
                return new UserRolesReply(List.of());
            }
            List<Long> userIds = mappings.stream().map(mapping -> mapping.userId).distinct().toList();
            Map<Long, UserData> dataByUser = new HashMap<>();
            for (UserData data : userDataLoader.load(userIds)) {
                dataByUser.put(data.getUserId(), data);
            }

            List<UserRoleSummary> roles = new ArrayList<>(mappings.size());
            for (AccountDAO.ZoneIdUserId mapping : mappings) {
                UserData data = dataByUser.get(mapping.userId);
                if (data == null) {
                    roles.add(new UserRoleSummary(mapping.zoneId, mapping.userId, 0L, false));
                    continue;
                }
                if (data.getAccountId() != request.accountId() || data.getZoneId() != mapping.zoneId) {
                    throw new IllegalStateException("userdata 与 account2zone 不一致：userId=" + mapping.userId
                            + " mappingAccount=" + request.accountId() + " dataAccount=" + data.getAccountId()
                            + " mappingZone=" + mapping.zoneId + " dataZone=" + data.getZoneId());
                }
                long lastLogin = data.getLatestLoginTime() == null ? 0L : data.getLatestLoginTime().getTime();
                roles.add(new UserRoleSummary(mapping.zoneId, mapping.userId, lastLogin, true));
            }
            return new UserRolesReply(roles);
        }
    }
}
