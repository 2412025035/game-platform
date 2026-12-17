/**
 * 行为信号明细的保留与清理：把「保留天数 + 每批条数」换算成删除截止时刻，并执行分批删除。
 *
 * <p><b>定位</b>：数据生命周期管理，不是风控判定。策略部分
 * （{@code RiskSignalRetentionPolicy}）是纯计算；存储部分（{@code JdbcRiskSignalRetentionStore}）
 * 只在独立入口 {@code RiskSignalRetentionMain} 里使用，不进入游戏主进程的热路径。
 *
 * <p><b>边界</b>：只读写信号明细表；不触碰玩家数据与风控运行时状态。
 */
package com.zyd.game.gameserver.risk.retention;
