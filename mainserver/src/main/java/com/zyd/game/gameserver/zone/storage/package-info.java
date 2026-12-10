/**
 * <b>合服单元的库路由</b>：{@code unitId → zone_u<unitId>} 的 {@code SqlExecutor}。
 *
 * <p><b>为什么单独一层</b>：服共有资产（公会、排行榜、世界 Boss、全服计数器）都落在
 * 「一个合服单元一个库」里。若每处仓储各自去 {@code DbManager.getDb("zone_u" + unitId)}，
 * 拼库名的规则就散落在调用点上 —— 漏改一处就是「读到另一个单元的库」，
 * 而这种错误不会抛异常（库存在、表存在，只是数据属于别的服）。
 * 所以库名解析只在本包做一次，其余地方只拿 {@link com.zyd.game.gameserver.zone.storage.ZoneDbRouter}。
 *
 * <p><b>按区服 id 的路由</b>：{@link com.zyd.game.gameserver.zone.storage.ZoneShardRouter}
 * 多一步「{@code zoneId → unitId}」，供活动、排行榜、世界 Boss、区服计数器这类手里只有
 * {@code zoneId} 的调用方使用。它复用 {@link com.zyd.game.gameserver.zone.storage.ZoneDbRouter}
 * 的「单元 → 库名」解析，并把合服重定向收在 {@code ZoneTopologySnapshot#unitIdOfZone(int)} 一处。
 * <b>有 zoneId 就用 {@code ZoneShardRouter}，不要再自己查快照拼库名。</b>
 *
 * <p><b>依赖方向</b>：本包只依赖 {@code zone.config}（拓扑快照）、{@code db.runtime}（{@code DbManager}）
 * 与 {@code db.shard}（{@code ShardRouter}）。
 * <b>不依赖</b>任何业务仓储，也不被 {@code zone} 包反向依赖 —— 组合根负责把
 * 「当前拓扑快照的 {@code Supplier}」传进来（热更后自动看到新单元）。
 *
 * <p><b>并发</b>：无状态（每次调用都重新读快照），线程安全。
 */
package com.zyd.game.gameserver.zone.storage;
