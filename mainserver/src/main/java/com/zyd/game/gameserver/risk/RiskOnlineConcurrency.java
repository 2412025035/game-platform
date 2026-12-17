package com.zyd.game.gameserver.risk;

import java.util.List;
import com.zyd.game.risk.OnlineConcurrencyAnalyzer;

/**
 * <b>在线并发结果的进程级持有者</b>：定时任务整体替换，读路径只读引用。
 *
 * <p>存放 {@link OnlineConcurrencyAnalyzer.Peer} 快照（同 IP 在线号数），供日志、运维排查，
 * 以及将来的评分规则读取。不做处置 —— 判定留给风控服务。
 *
 * <p><b>并发</b>：{@code volatile} 整体替换，读者永远看到一致快照。
 */
public final class RiskOnlineConcurrency {

    private static volatile List<OnlineConcurrencyAnalyzer.Peer> latest = List.of();

    private RiskOnlineConcurrency() {
    }

    /** 发布一份新结果（定时任务调用）；{@code null} 视为空。 */
    public static void publish(List<OnlineConcurrencyAnalyzer.Peer> peers) {
        latest = peers == null ? List.of() : List.copyOf(peers);
    }

    /** 当前结果（按号数降序、玩家 id 升序）。 */
    public static List<OnlineConcurrencyAnalyzer.Peer> latest() {
        return latest;
    }

    /** 恢复空结果（关服 / 用例）。 */
    public static void reset() {
        latest = List.of();
    }
}
