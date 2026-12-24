/**
 * <b>结算入账</b>：把跨服房间产出的一局结算，按 {@code (roundId, userId)} 幂等地记进玩家账。
 *
 * <p><b>定位</b>：服务端能力层。入站操作是 {@code com.zyd.game.gameserver.peer.PeerSettlementApplyOperation}
 * （{@code user.settlement.apply}），协议在 {@code com.zyd.game.rpc.settlement}，
 * 事实模型在 {@code com.zyd.game.misc.room.core.SettlementFact}。
 *
 * <p><b>依赖方向</b>：本包依赖 {@code user.mark}（积分计数器）、{@code db.shard}（分片路由）
 * 与 {@code rpc.settlement}（请求/应答 DTO）。<b>不要</b>让它依赖房间或对局模块：
 * 结算只认「一局一人一份分数变化」，输赢判定属于跨服房间。
 *
 * <p><b>写入顺序</b>：先写判重记录（{@code user_settlement}）再改积分。崩溃窗口留在
 * 「有记录、分没加」这一侧 —— 它可以被对账发现；反过来「分加了、没记录」会被重投再加一次。
 *
 * <p><b>不做什么</b>：不写对局状态、不发邮件、不决定保留期（部署方按时间索引清理）。
 */
package com.zyd.game.gameserver.user.settlement;
