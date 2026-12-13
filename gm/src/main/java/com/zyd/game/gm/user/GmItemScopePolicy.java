package com.zyd.game.gm.user;

import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.zyd.game.gm.security.GmOperatorTable;
import com.zyd.game.gm.security.GmSecurityProperties;

/**
 * <b>发放范围校验</b>：把「这个操作员能不能发这些物品」从「有没有 {@code GM_OPERATOR} 角色」
 * 收窄到白名单。
 *
 * <h2>为什么在 GM 端、受理之前拦</h2>
 * 受理会写 {@code gm_item_command}（一条可恢复的意图），随后经 RPC 打到游戏服。
 * 若不在这里拦：库里有了一条「被受理但注定越权」的命令，运维看到的是「一直 UNKNOWN」，
 * 而真实原因要翻授权配置才能知道。<b>越权必须在产生副作用之前变成 403</b>。
 *
 * <h2>为什么要管「重试」</h2>
 * 重试是按 {@code commandId} 推进一条<b>已经存在</b>的命令。若只校验新请求，
 * 低权限操作员只要知道 id 就能推进高权限命令 —— 那等于把限制废掉。
 * 所以 {@code /retry} 也要用<b>那条命令自己的 items</b> 过一遍本类。
 *
 * <h2>默认不限制</h2>
 * 没配 {@code scope} 的操作员视为不限（与「加密能力默认关闭」同一个取舍：升级一次部署
 * 不该因为少配一个键就不能用）。<b>代价必须写清楚</b>：这意味着「只配了角色」的部署
 * 仍然可以发任何物品；要收紧就得显式配白名单。
 *
 * <p><b>并发</b>：不可变（只持有不可变的操作员表），可并发调用。
 */
public final class GmItemScopePolicy {

    /** 越权的原因码（进返回体，便于脚本与界面区分）。 */
    public static final String REASON_DENIED = "ITEM_SCOPE_DENIED";

    private final GmOperatorTable table;

    public GmItemScopePolicy(GmOperatorTable table) {
        this.table = Objects.requireNonNull(table, "table 不能为 null");
    }

    /**
     * 校验一次发放（新受理与重试共用）。
     *
     * @param operator 操作员登录名（来自认证会话）
     * @param userId   目标玩家（按区服细分时用来判定「这个玩家属于哪个区」）
     * @param items    这次要发的物品
     * @throws GmItemScopeException 目标玩家不在允许的区服，或有任一项物品不在允许范围内
     */
    public void check(String operator, long userId, List<GmItemCommand.Row> items) {
        GmSecurityProperties.ItemScope scope = table.scopes().get(operator);
        if (scope == null || isUnrestricted(scope)) {
            return;
        }
        checkZone(operator, scope, userId);
        Set<String> allowedTypes = Set.copyOf(scope.itemTypes());
        Set<Integer> allowedDefineIds = Set.copyOf(scope.defineIds());
        for (GmItemCommand.Row item : items) {
            if (!allowedTypes.isEmpty() && !allowedTypes.contains(item.type())) {
                throw denied(operator, scope, "种类「" + item.type() + "」不在允许范围内");
            }
            if (!allowedDefineIds.isEmpty() && !allowedDefineIds.contains(item.defineId())) {
                throw denied(operator, scope, "定义 id " + item.defineId() + " 不在允许范围内");
            }
        }
    }

    /** 配置的原始区白名单；空 = 不限区。广播 ALL 只有空名单才允许。 */
    public Set<Integer> zoneIds(String operator) {
        GmSecurityProperties.ItemScope scope = table.scopes().get(operator);
        if (scope == null || scope.zoneIds() == null) {
            return Set.of();
        }
        return Set.copyOf(scope.zoneIds());
    }

    /** 该操作员是不是「不限范围」（供界面提示与日志用）。 */
    public boolean isUnrestricted(String operator) {
        GmSecurityProperties.ItemScope scope = table.scopes().get(operator);
        return scope == null || isUnrestricted(scope);
    }

    private static boolean isUnrestricted(GmSecurityProperties.ItemScope scope) {
        return scope.itemTypes().isEmpty() && scope.defineIds().isEmpty() && isZoneUnrestricted(scope);
    }

    /** {@code zoneIds} 不配（或配成空数组）= 不限区服。 */
    private static boolean isZoneUnrestricted(GmSecurityProperties.ItemScope scope) {
        return scope.zoneIds() == null || scope.zoneIds().isEmpty();
    }

    /**
     * <b>按区服细分</b>：目标玩家所属的<b>原始区号</b>必须在白名单里。
     *
     * <p><b>为什么按原始区号而不是合服单元</b>：玩家 id 的前缀是注册区号，合服后不变；
     * 按合服单元配置的话，每次合服都要改一遍授权，而漏改的表现是「合服后突然越权、
     * 或突然什么都发不出」—— 两种结果都不会报错，只会被事后发现。
     *
     * <p><b>为什么非法 userId 直接拒</b>：判不出区号就无法回答「能不能管这个玩家」。
     * 这里默认放行等于开了一个绕过白名单的口子 —— 构造一个解不出区号的 id 即可。
     */
    private static void checkZone(String operator, GmSecurityProperties.ItemScope scope, long userId) {
        if (isZoneUnrestricted(scope)) {
            return;
        }
        int zoneId;
        try {
            zoneId = com.zyd.game.misc.zone.ZoneUserIdCodec.originZoneIdOf(userId);
        } catch (IllegalArgumentException e) {
            throw denied(operator, scope, "目标 userId " + userId + " 不是合法的区服编码，无法判定它属于哪个区");
        }
        if (!scope.zoneIds().contains(zoneId)) {
            throw denied(operator, scope, "目标玩家属于 " + zoneId + " 服，不在允许的区服范围内");
        }
    }

    private static GmItemScopeException denied(String operator, GmSecurityProperties.ItemScope scope,
                                               String detail) {
        // 消息里给「允许范围」是刻意的：只说「不允许」会让操作员逐个试，
        // 而每次试都会进审计表（403 也记），把真正的信号淹掉。
        return new GmItemScopeException(REASON_DENIED,
                "操作员「" + operator + "」无权做这次发放：" + detail
                        + "。允许的种类=" + scope.itemTypes()
                        + " 允许的定义 id=" + scope.defineIds()
                        + " 允许的区服=" + scope.zoneIds()
                        + "（配置键 gm.security.operators[*].scope）");
    }
}
