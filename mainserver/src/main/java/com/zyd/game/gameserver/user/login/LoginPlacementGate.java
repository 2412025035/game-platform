package com.zyd.game.gameserver.user.login;

import com.zyd.game.gameserver.zone.placement.PlacementDecision;
import com.zyd.game.gameserver.zone.placement.PlacementRuntime;

/**
 * <b>登录闸的归属判定</b>：把「这个单元现在归谁、能不能接新登录」翻译成登录处置。
 *
 * <p><b>为什么单独成类</b>：{@code AbstractLoginRegistrar} 依赖引擎会话与配置缓存，整条
 * 登录链在单测里起不来；把纯判定抽出来后，「排空拒绝 / 失权拒绝 / 没有归属记录放行」
 * 三条路都能被确定性地钉住。
 *
 * <p><b>三种处置</b>：
 * <ul>
 *   <li>{@link Decision#ALLOW}：{@code ACTIVE} 且本机持有，或没有归属记录（P0 静态口径）——
 *       按接入前行为继续；</li>
 *   <li>{@link Decision#MIGRATING}：本机正在排空/已刷完 —— 拒绝新登录，客户端稍后重试；</li>
 *   <li>{@link Decision#NOT_OWNER}：归属在别的节点或本机已失权 —— 拒绝，玩家应去新主；
 *       客户端目前没有重定向协议，所以按「不能登录」处理，不假装成功。</li>
 * </ul>
 *
 * <p><b>为什么拒绝时也要计数</b>：{@code deniedMigrating} / {@code deniedNotOwner} 是
 * 「归属与登录路由不一致」的唯一精确信号；不打日志（登录失败本身会打），只累加计数。
 *
 * <p><b>并发</b>：无状态；{@link PlacementRuntime} 与计数都是线程安全的。
 */
final class LoginPlacementGate {

    private LoginPlacementGate() {
    }

    enum Decision {
        ALLOW,
        MIGRATING,
        NOT_OWNER
    }

    /**
     * @param unitId 玩家要登录的合服单元
     * @return 登录处置；没有 {@link PlacementRuntime} 时恒为 {@link Decision#ALLOW}
     */
    static Decision check(int unitId) {
        PlacementRuntime runtime = PlacementRuntime.current().orElse(null);
        if (runtime == null) {
            return Decision.ALLOW;
        }
        PlacementDecision placement = runtime.decisionOf(unitId);
        switch (placement) {
            case MIGRATING:
                runtime.stats().markDeniedMigrating();
                return Decision.MIGRATING;
            case NOT_OWNER:
                runtime.stats().markDeniedNotOwner();
                return Decision.NOT_OWNER;
            case ALLOW:
            case UNKNOWN:
            default:
                // UNKNOWN = 没有该单元的归属记录：P0 静态口径下这是常态，必须放行。
                return Decision.ALLOW;
        }
    }
}
