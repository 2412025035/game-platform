/**
 * 跨服匹配队列只读查询（GM 工作台 A6-3a）。
 *
 * <p>仅读 Redis 的匹配队列键（{@code match:<scope>:<roomType>:<bucket>} / {@code match:<roomType>:<bucket>}）：
 * 列表用 {@code SCAN} + {@code ZCARD}，详情用 {@code ZRANGE} + 成员编码解析；不修改任何队列状态。
 *
 * <p>默认关闭（{@code gm.crossserver.enabled=false}），开启需配 {@code gm.crossserver.redis.*}。
 * 房间 / 分片占用仍看控制面 placement 看板，不新增跨服节点管理接口；强制解散等写操作不在这里（A6-3b）。
 */
package com.zyd.game.gm.crossserver;
