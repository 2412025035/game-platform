package com.zyd.game.gameserver.risk;

import java.util.EnumMap;
import java.util.Map;

import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserData;
import com.zyd.game.risk.WhitelistTargetType;

/**
 * <b>本次请求的白名单维度取值</b>：限频与采集共用同一份。
 *
 * <h2>为什么只放能无代价拿到的维度</h2>
 * 会话上现成的是玩家 id；账号 id 在已加载的玩家数据里（内存读）；设备指纹与 IP 段
 * 需要额外的数据来源，拿不到就不放进去（白名单按「缺的维度不参与匹配」处理）。
 * <b>绝不为了补一个维度去查库</b>：这段代码在每条指令的入口上。
 *
 * <p><b>并发</b>：无状态，纯函数。
 */
final class RiskTargets {

    private RiskTargets() {
    }

    /**
     * @param session 会话（可空）
     * @param userId  玩家 id
     * @return 维度 → 值；至少含 {@link WhitelistTargetType#USER_ID}（{@code userId > 0} 时）
     */
    static Map<WhitelistTargetType, String> of(Session session, long userId) {
        Map<WhitelistTargetType, String> targets = new EnumMap<>(WhitelistTargetType.class);
        if (userId > 0) {
            targets.put(WhitelistTargetType.USER_ID, Long.toString(userId));
        }
        long accountId = accountIdOf(session);
        if (accountId > 0) {
            targets.put(WhitelistTargetType.ACCOUNT_ID, Long.toString(accountId));
        }
        return targets;
    }

    /** 已加载的玩家数据里的账号 id；拿不到返回 0（不查库）。 */
    static long accountIdOf(Session session) {
        try {
            Object user = session == null ? null : session.getPropValue(User.class);
            if (!(user instanceof User u)) {
                return 0L;
            }
            UserData data = u.getUserPropMaybeNull(UserPropKey.USER_DATA);
            return data == null ? 0L : data.getAccountId();
        } catch (RuntimeException e) {
            return 0L;
        }
    }
}
