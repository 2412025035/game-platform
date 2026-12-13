package com.zyd.game.gameserver.user.login;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.base.util.Collects;
import com.zyd.game.gameserver.id.ZoneUserIdAllocator;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.peer.PeerOperations;
import com.zyd.game.gameserver.user.AccountDAO;
import com.zyd.game.gameserver.user.UserDAO;
import com.zyd.game.gameserver.user.UserData;
import com.zyd.game.gameserver.zone.LocalEndpoint;
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.rpc.account.AccountCalls;
import com.zyd.game.rpc.account.UserResolveContract;
import com.zyd.game.rpc.account.UserResolveOutcome;
import com.zyd.game.rpc.account.UserResolveReply;
import com.zyd.game.rpc.account.UserResolveRequest;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.contract.PeerBindings;

/**
 * 入站操作 {@code user.resolveOrCreate}：账号 + 请求区服 → 真实用户与有效连接地址。
 *
 * <p>区服解析与准入复用 {@link LoginZoneAccess}；唯一键 {@code account2zone} 负责并发建号裁决。
 * 应答中的 zoneId/hostPort 永远是当前可连接的有效区，原始注册区号只用于校验 userId 前缀。
 */
public final class PeerUserResolveOperation {

    public static final String OPERATION = AccountCalls.OPERATION_USER;

    private PeerUserResolveOperation() {
    }

    public static void register(String expectedToken) {
        for (Map.Entry<String, PeerCallHandler> entry : bind(expectedToken).entrySet()) {
            PeerOperations.register(entry.getKey(), entry.getValue());
        }
    }

    static Map<String, PeerCallHandler> bind(String expectedToken) {
        String token = expectedToken == null ? "" : expectedToken.trim();
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(UserResolveContract.class,
                new ResolveService(), AccountCalls.userCodecs());
        if (token.isEmpty()) {
            return handlers;
        }
        Map<String, PeerCallHandler> guarded = new LinkedHashMap<>();
        for (Map.Entry<String, PeerCallHandler> entry : handlers.entrySet()) {
            PeerCallHandler delegate = entry.getValue();
            guarded.put(entry.getKey(), call -> {
                if (!token.equals(call.contextOrEmpty("token"))) {
                    throw new PeerCallRejectedException("BAD_TOKEN",
                            "口令不匹配：user.resolveOrCreate 只接受配置里 token 一致的对端");
                }
                return delegate.handle(call);
            });
        }
        return guarded;
    }

    static final class ResolveService implements UserResolveContract {

        @Override
        public UserResolveReply resolveOrCreate(UserResolveRequest request) {
            if (request == null) {
                throw new PeerCallRejectedException("BAD_REQUEST", "缺少用户解析请求");
            }
            if (request.accountId() <= 0) {
                throw new PeerCallRejectedException("BAD_REQUEST", "accountId 必须为正：" + request.accountId());
            }
            LoginZoneAccess.Result access = LoginZoneAccess.resolveAndCheck(request.zoneId());
            if (!access.allowed()) {
                return UserResolveReply.rejected(access.rejection());
            }
            Zone zone = access.zone();
            int validZoneId = zone.getZoneId();
            List<Integer> unitZoneIds = zone.getZoneUnit().getResourceConfig().getZoneIdList();

            List<AccountDAO.ZoneIdUserId> existing = AccountDAO.selectZoneIdUserIdByAccountZone(
                    AccountDAO.router(), request.accountId(), unitZoneIds);
            if (!Collects.isEmpty(existing)) {
                return reuse(existing, validZoneId, zone, request.accountId());
            }

            int originZoneId = UserIdZoneConfirmation.confirmCreationZone(validZoneId, unitZoneIds);
            long newUserId = ZoneUserIdAllocator.nextUserId(originZoneId);
            try {
                AccountDAO.insertAccount2Zone(AccountDAO.router(), request.accountId(), originZoneId, newUserId);
            } catch (RuntimeException conflict) {
                List<AccountDAO.ZoneIdUserId> winner = AccountDAO.selectZoneIdUserIdByAccountZone(
                        AccountDAO.router(), request.accountId(), unitZoneIds);
                if (Collects.isEmpty(winner)) {
                    throw conflict;
                }
                return reuse(winner, validZoneId, zone, request.accountId());
            }
            insertMissingUserData(request.accountId(), originZoneId, newUserId);
            MainLogger.userLog.info("<PeerUserResolveOperation> 新建角色：accountId={} zoneId={} userId={}",
                    request.accountId(), originZoneId, newUserId);
            return ok(newUserId, true, zone);
        }

        private static UserResolveReply reuse(List<AccountDAO.ZoneIdUserId> existing, int requestedZoneId,
                                              Zone zone, long accountId) {
            AccountDAO.ZoneIdUserId chosen = existing.stream()
                    .filter(zu -> zu.zoneId == requestedZoneId)
                    .findFirst()
                    .orElse(existing.get(0));
            List<Integer> unitZoneIds = zone.getZoneUnit().getResourceConfig().getZoneIdList();
            long userId = UserIdZoneConfirmation.confirmExisting(chosen.userId, chosen.zoneId, unitZoneIds);
            UserData userData = UserDAO.selectUserData(UserDAO.userDataCatalog(), userId);
            if (userData == null) {
                // 这是 mapping 已提交、userdata 未提交的可恢复窗口。只补同一个 userId 的空角色行；
                // 如果行其实存在但读取异常，异常会向上抛出，不会走到这里。
                insertMissingUserData(accountId, chosen.zoneId, userId);
                MainLogger.userLog.warn("<PeerUserResolveOperation> 补齐缺失的 userdata：accountId={} zoneId={} userId={}",
                        accountId, chosen.zoneId, userId);
            } else if (userData.getAccountId() != accountId || userData.getZoneId() != chosen.zoneId) {
                throw new IllegalStateException("userdata 与 account2zone 不一致：userId=" + userId
                        + " mappingAccount=" + accountId + " dataAccount=" + userData.getAccountId()
                        + " mappingZone=" + chosen.zoneId + " dataZone=" + userData.getZoneId());
            }
            if (chosen.zoneId != requestedZoneId) {
                MainLogger.userLog.info("<PeerUserResolveOperation> 复用已有角色：请求 zoneId={} 但注册区号={}"
                        + " userId={}（同单元内以注册区为准）", requestedZoneId, chosen.zoneId, userId);
            }
            return ok(userId, false, zone);
        }

        private static void insertMissingUserData(long accountId, int originZoneId, long userId) {
            // INSERT IGNORE：并发恢复同一个 mapping 时只有一个写入；已存在的角色内容绝不覆盖。
            UserDAO.insertUserDataIgnore(UserDAO.userDataCatalog(), userId, accountId, originZoneId);
        }

        private static UserResolveReply ok(long userId, boolean created, Zone zone) {
            return UserResolveReply.ok(userId, created, zone.getZoneId(), zone.getZoneUnitId(),
                    LocalEndpoint.hostPort());
        }
    }
}
