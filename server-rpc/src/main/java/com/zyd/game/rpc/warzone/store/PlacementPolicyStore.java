package com.zyd.game.rpc.warzone.store;

import java.util.Optional;

import com.zyd.game.misc.warzone.placement.PlacementPolicy;

/**
 * 承载策略的存储端口：每个用途一行。
 *
 * <p><b>为什么策略是可选的</b>：没有策略行 = 该用途还没安排承载（返回空），
 * 由调用方决定「告警并要求先配置」，而不是替它猜一份默认策略 ——
 * 猜出来的默认值会让「没配」看起来像「配好了」。
 */
public interface PlacementPolicyStore {

    Optional<PlacementPolicy> policy(String purpose);

    /** 写入或覆盖（版本号由调用方递增；这里不替它加）。 */
    void save(PlacementPolicy policy, String operator, long nowMs);
}
