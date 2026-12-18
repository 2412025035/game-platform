package com.zyd.game.gameserver.user.login;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.gameserver.peer.PeerOperations;
import com.zyd.game.gameserver.peer.TokenGuard;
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

/** {@code user.listRoles}：从账号分片读 mapping，再按 userId 分片批量读角色摘要与名称。 */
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
        return TokenGuard.guard(handlers, expectedToken);
    }

    @FunctionalInterface
    interface MappingLoader {
        List<AccountDAO.ZoneIdUserId> load(long accountId);
    }

    @FunctionalInterface
    interface UserDataLoader {
        List<UserData> load(List<Long> userIds);
    }

    @FunctionalInterface
    interface RoleNameLoader {
        Map<Long, String> load(List<Long> userIds);
    }

    static final class ResolveService implements UserRolesContract {

        private final MappingLoader mappingLoader;
        private final UserDataLoader userDataLoader;
        private final RoleNameLoader roleNameLoader;

        ResolveService() {
            this(AccountDAO::selectAllZoneIdUserIdByAccount,
                    ids -> UserDAO.selectUserDatas(UserDAO.userDataCatalog(), ids),
                    ids -> UserDAO.selectRoleNames(UserDAO.userDataCatalog(), ids));
        }

        ResolveService(MappingLoader mappingLoader, UserDataLoader userDataLoader) {
            this(mappingLoader, userDataLoader, ids -> Map.of());
        }

        ResolveService(MappingLoader mappingLoader, UserDataLoader userDataLoader,
                       RoleNameLoader roleNameLoader) {
            this.mappingLoader = mappingLoader;
            this.userDataLoader = userDataLoader;
            this.roleNameLoader = roleNameLoader;
        }

        @Override
        public UserRolesReply listRoles(UserRolesRequest originalRequest) {
            if (originalRequest == null || originalRequest.accountId() <= 0) {
                throw new PeerCallRejectedException("BAD_REQUEST", "角色查询缺少合法 accountId");
            }
            UserRolesRequest request = originalRequest.normalized();
            List<AccountDAO.ZoneIdUserId> mappings = mappingLoader.load(request.accountId());
            if (mappings.size() > UserRolesReply.MAX_ROLES) {
                throw new IllegalStateException("账号角色映射超过上限：accountId=" + request.accountId()
                        + " count=" + mappings.size());
            }
            List<AccountDAO.ZoneIdUserId> selected = new ArrayList<>(mappings.size());
            for (AccountDAO.ZoneIdUserId mapping : mappings) {
                if (!request.hasZoneFilter() || mapping.zoneId == request.zoneId()) {
                    selected.add(mapping);
                }
            }
            if (selected.isEmpty()) {
                return new UserRolesReply(List.of());
            }
            List<Long> userIds = selected.stream().map(mapping -> mapping.userId).distinct().toList();
            Map<Long, UserData> dataByUser = new HashMap<>();
            for (UserData data : userDataLoader.load(userIds)) {
                dataByUser.put(data.getUserId(), data);
            }
            Map<Long, String> names = roleNameLoader.load(userIds);

            List<UserRoleSummary> roles = new ArrayList<>(selected.size());
            for (AccountDAO.ZoneIdUserId mapping : selected) {
                UserData data = dataByUser.get(mapping.userId);
                String roleName = names.get(mapping.userId);
                if (data == null) {
                    if (!request.hasNameFilter() || roleName != null && roleName.contains(request.roleName())) {
                        roles.add(new UserRoleSummary(mapping.zoneId, mapping.userId, 0L, false, roleName));
                    }
                    continue;
                }
                if (data.getAccountId() != request.accountId() || data.getZoneId() != mapping.zoneId) {
                    throw new IllegalStateException("userdata 与 account2zone 不一致：userId=" + mapping.userId
                            + " mappingAccount=" + request.accountId() + " dataAccount=" + data.getAccountId()
                            + " mappingZone=" + mapping.zoneId + " dataZone=" + data.getZoneId());
                }
                if (request.hasNameFilter()
                        && (roleName == null || !roleName.contains(request.roleName()))) {
                    continue;
                }
                long lastLogin = data.getRawLatestLoginTime() == null
                        ? 0L : data.getRawLatestLoginTime().getTime();
                roles.add(new UserRoleSummary(mapping.zoneId, mapping.userId, lastLogin, true, roleName));
            }
            return new UserRolesReply(roles);
        }
    }
}
