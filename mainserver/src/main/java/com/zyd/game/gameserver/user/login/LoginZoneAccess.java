package com.zyd.game.gameserver.user.login;

import com.zyd.game.base.util.Strings;
import com.zyd.game.gameserver.config.ConfigCaches;
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.misc.consts.CommonConfigKeys;
import com.zyd.game.rpc.account.UserResolveOutcome;

/**
 * 登录与选服 RPC 共用的区服解析、准入规则。
 *
 * <p>顺序与原 {@code AbstractLoginRegistrar#validateLogin} 保持一致：先解析老区合服重定向，
 * 再判断满员、开放、关闭、归属迁移和全局/分区禁用。这里不读取 token、不校验用户归属，
 * 因为那些步骤依赖具体登录方式。
 */
public final class LoginZoneAccess {

    private LoginZoneAccess() {
    }

    public record Result(Zone zone, int requestedZoneId, UserResolveOutcome rejection) {

        public boolean allowed() {
            return zone != null && rejection == UserResolveOutcome.OK;
        }

        public static Result allowed(Zone zone, int requestedZoneId) {
            return new Result(zone, requestedZoneId, UserResolveOutcome.OK);
        }

        public static Result rejected(Zone zone, int requestedZoneId, UserResolveOutcome reason) {
            return new Result(zone, requestedZoneId, reason);
        }

        public static Result rejected(int requestedZoneId, UserResolveOutcome reason) {
            return new Result(null, requestedZoneId, reason);
        }
    }

    /** 解析请求区号（允许合服老区）并执行完整准入检查。 */
    public static Result resolveAndCheck(int requestedZoneId) {
        Zone zone = requestedZoneId <= 0 ? ZoneService.instance.getDefaultZone()
                : ZoneService.instance.getZone(requestedZoneId);
        if (zone == null && requestedZoneId > 0) {
            Integer redirected = ZoneService.instance.resolveZoneIdAfterMerge(requestedZoneId);
            if (redirected != null) {
                zone = ZoneService.instance.getZone(redirected);
            }
        }
        if (zone == null) {
            return Result.rejected(requestedZoneId, UserResolveOutcome.ZONE_NOT_FOUND);
        }
        if (zone.isUserFull()) {
            return Result.rejected(requestedZoneId, UserResolveOutcome.ZONE_FULL);
        }
        if (!zone.isOpen()) {
            return Result.rejected(requestedZoneId, UserResolveOutcome.ZONE_CLOSED);
        }
        if (zone.isWillDestroy()) {
            return Result.rejected(zone, requestedZoneId, UserResolveOutcome.ZONE_CLOSED);
        }
        LoginPlacementGate.Decision placement = LoginPlacementGate.check(zone.getZoneUnitId());
        if (placement == LoginPlacementGate.Decision.MIGRATING
                || placement == LoginPlacementGate.Decision.NOT_OWNER) {
            return Result.rejected(requestedZoneId, UserResolveOutcome.ZONE_MIGRATING);
        }
        String disableLoginZone = ConfigCaches.common()
                .getValueAsString(CommonConfigKeys.DISABLE_LOGIN_ZONE.getKey(), "").trim();
        if ("*".equals(disableLoginZone)) {
            return Result.rejected(requestedZoneId, UserResolveOutcome.ZONE_DISABLED);
        }
        if (Strings.isNotEmpty(disableLoginZone)
                && Strings.splitToInts(disableLoginZone, "#").contains(zone.getZoneId())) {
            return Result.rejected(requestedZoneId, UserResolveOutcome.ZONE_DISABLED);
        }
        return Result.allowed(zone, requestedZoneId);
    }
}
