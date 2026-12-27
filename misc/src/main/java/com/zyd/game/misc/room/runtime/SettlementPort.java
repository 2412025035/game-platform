package com.zyd.game.misc.room.runtime;

import com.zyd.game.misc.room.core.SettlementFact;

/**
 * 结算端口：房间结算后产出事实（必须幂等，见设计 §8）。
 *
 * <p>端口拿到的是已经展开到玩家的 {@link SettlementFact}：座位号在房间侧就映射成了
 * {@code userId}，接收方（游戏服）不需要认识房间的座位表。
 */
@FunctionalInterface
public interface SettlementPort {

    /**
     * @param fact 结算事实
     */
    void settled(SettlementFact fact);
}
