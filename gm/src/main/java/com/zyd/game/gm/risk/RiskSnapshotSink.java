package com.zyd.game.gm.risk;

import java.util.List;

/**
 * <b>快照发布端口</b>：把决策面这一轮的结论投影成执行面可轮询的快照。
 *
 * <p>执行面（游戏服 / 登录服）只读 {@code risk:snapshot:{group}} 的文本，
 * 不查 GM 库、不调 GM 接口。写方是 GM，读方是各服务，键名由
 * {@code com.zyd.game.risk.RiskSnapshotKeys} 统一定义。
 *
 * <p>发布失败<b>不影响</b>本轮已经落库的审核 / 处置流水：快照只是运行期投影，
 * 下一轮会重新发布。
 */
public interface RiskSnapshotSink {

    /**
     * 发布一轮结论。
     *
     * @param decisions 本轮全部结论（含 L0；实现自行过滤）
     * @param nowMs     当前时刻
     */
    void publish(List<RiskDecision> decisions, long nowMs);

    /** 不发布（默认：未配置镜像 Redis 时）。 */
    RiskSnapshotSink NONE = (decisions, nowMs) -> {
    };
}
