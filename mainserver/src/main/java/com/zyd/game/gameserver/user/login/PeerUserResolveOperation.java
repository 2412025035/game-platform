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
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.rpc.account.AccountCalls;
import com.zyd.game.rpc.account.UserResolveContract;
import com.zyd.game.rpc.account.UserResolveReply;
import com.zyd.game.rpc.account.UserResolveRequest;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.contract.PeerBindings;

/**
 * <b>入站操作 {@code user.resolveOrCreate}</b>：{@code (accountId, zoneId)} → {@code userId}。
 *
 * <h2>为什么在 login 包里</h2>
 * 建号的区号确认（{@link UserIdZoneConfirmation}）与发号（{@link ZoneUserIdAllocator}）
 * 已经在这里，而且它们正是「请求区服」与「注册区服」不一致时的判定规则。
 * 在别处重写一遍就会得到第二套规则。
 *
 * <h2>合服重定向</h2>
 * 请求的 {@code zoneId} 可能已被合掉：先查本进程活着的区服，查不到再问
 * {@link ZoneService#resolveZoneIdAfterMerge(int)}。应答里带<b>有效</b> zoneId，
 * 客户端必须按它连接（网关据此签发会话与位置）。
 *
 * <h2>并发的建号</h2>
 * {@code account2zone} 的主键 {@code (AccountId, ZoneId)} 是唯一性来源：
 * 插入失败说明别的实例刚建过，此时<b>回读并返回已有号</b>，而不是继续写 userdata
 * （否则会留下一条没有 mapping 的用户行）。
 *
 * <p><b>并发</b>：无状态；唯一性由存储保证。
 */
public final class PeerUserResolveOperation {

    /** 操作名（由契约推导）。 */
    public static final String OPERATION = AccountCalls.OPERATION_USER;

    private PeerUserResolveOperation() {
    }

    /** 登记入站操作。<b>必须在 {@code PeerService} 启动之前调</b>。 */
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

    /** 契约实现（包内可见，用例可构造）。 */
    static final class ResolveService implements UserResolveContract {

        @Override
        public UserResolveReply resolveOrCreate(UserResolveRequest request) {
            if (request == null) {
                throw new PeerCallRejectedException("BAD_REQUEST", "缺少用户解析请求");
            }
            if (request.accountId() <= 0) {
                throw new PeerCallRejectedException("BAD_REQUEST", "accountId 必须为正：" + request.accountId());
            }
            Zone zone = resolveZone(request.zoneId());
            int validZoneId = zone.getZoneId();
            List<Integer> unitZoneIds = zone.getZoneUnit().getResourceConfig().getZoneIdList();

            List<AccountDAO.ZoneIdUserId> existing = AccountDAO.selectZoneIdUserIdByAccountZone(
                    AccountDAO.router(), request.accountId(), unitZoneIds);
            if (!Collects.isEmpty(existing)) {
                return reuse(existing, validZoneId, zone);
            }

            int originZoneId = UserIdZoneConfirmation.confirmCreationZone(validZoneId, unitZoneIds);
            long newUserId = ZoneUserIdAllocator.nextUserId(originZoneId);
            try {
                AccountDAO.insertAccount2Zone(AccountDAO.router(), request.accountId(), originZoneId, newUserId);
            } catch (RuntimeException conflict) {
                // 竞争失败：另一个实例刚建过。回读，不写 userdata（否则留下无 mapping 的用户行）。
                List<AccountDAO.ZoneIdUserId> winner = AccountDAO.selectZoneIdUserIdByAccountZone(
                        AccountDAO.router(), request.accountId(), unitZoneIds);
                if (Collects.isEmpty(winner)) {
                    throw conflict;
                }
                return reuse(winner, validZoneId, zone);
            }
            UserDAO.insertUserData(UserDAO.userDataCatalog(), newUserId, request.accountId(), originZoneId);
            MainLogger.defaultLog.info("<PeerUserResolveOperation> 新建角色：accountId={} zoneId={} userId={}",
                    request.accountId(), originZoneId, newUserId);
            return new UserResolveReply(newUserId, true, originZoneId, zone.getZoneUnitId());
        }

        private static UserResolveReply reuse(List<AccountDAO.ZoneIdUserId> existing, int requestedZoneId,
                                              Zone zone) {
            AccountDAO.ZoneIdUserId chosen = existing.stream()
                    .filter(zu -> zu.zoneId == requestedZoneId)
                    .findFirst()
                    .orElse(existing.get(0));
            List<Integer> unitZoneIds = zone.getZoneUnit().getResourceConfig().getZoneIdList();
            long userId = UserIdZoneConfirmation.confirmExisting(chosen.userId, chosen.zoneId, unitZoneIds);
            if (chosen.zoneId != requestedZoneId) {
                MainLogger.defaultLog.info("<PeerUserResolveOperation> 复用已有角色：请求 zoneId={} 但注册区号={}"
                        + " userId={}（同单元内以注册区为准）", requestedZoneId, chosen.zoneId, userId);
            }
            return new UserResolveReply(userId, false, chosen.zoneId, zone.getZoneUnitId());
        }

        /** 请求区服 → 本进程活着的区服（含合服重定向）。 */
        private static Zone resolveZone(int requestedZoneId) {
            Zone zone = ZoneService.instance.getZone(requestedZoneId);
            if (zone != null) {
                return zone;
            }
            Integer redirected = ZoneService.instance.resolveZoneIdAfterMerge(requestedZoneId);
            Zone target = redirected == null ? null : ZoneService.instance.getZone(redirected);
            if (target == null) {
                throw new PeerCallRejectedException("ZONE_NOT_FOUND",
                        "区服 " + requestedZoneId + " 在本进程没有活着区服，也不是可重定向的合服老区号");
            }
            return target;
        }
    }
}
