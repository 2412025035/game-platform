/**
 * <b>合服单元的归属快照与路由视图</b>：谁（哪个节点、第几代）拥有某个单元，以及该单元能否接业务。
 *
 * <h2>本包负责什么</h2>
 * <ul>
 *   <li>{@code PlacementSnapshot}：某一轮加载得到的<b>全量、不可变</b>归属快照；</li>
 *   <li>{@code PlacementSource}：快照的来源（{@code static} 或 {@code resource-lease}）；</li>
 *   <li>{@code StaticPlacementSource}：把 {@code ZoneResource.NodeId} 读成「单元到节点」；</li>
 *   <li>{@code LeaseAwarePlacementSource} + {@code DbPlacementLeaseReader}：意图 + {@code game_unit_lease}；</li>
 *   <li>{@code UnitPlacement} / {@code PlacementState} / {@code PlacementDecision}：归属、状态与「能不能接业务」；</li>
 *   <li>{@code DrainCoordinator} + {@code PlacementLeaseWriter}：DRAINING 时踢人/刷库/上报 FLUSHED；</li>
 *   <li>{@code PlacementStats}：计数出口（拒绝、路由、排空各阶段的精确信号）。</li>
 * </ul>
 *
 * <h2>边界（读之前必须知道）</h2>
 * <ul>
 *   <li><b>不决定「用户归谁」</b>：归属按合服单元（{@code ZoneResourceId}）一行，不按用户；
 *       {@code userId} 只用于反查单元；</li>
 *   <li><b>P1a 起被登录闸与写闸消费</b>：{@code LoginPlacementGate} 在 DRAINING 时拒绝新登录，
 *       {@code UserItemWriteGate} 在 MIGRATING/NOT_OWNER 时拒绝新写；没有归属记录时放行
 *       （与接入前一致）；</li>
 *   <li><b>P1b 起来源可以是 {@code resource-lease}</b>：{@code ZoneResource.NodeId}（意图）+
 *       {@code game_unit_lease}（运行期状态/代次/租约）；表不存在或没有行时回落静态归属；</li>
 *   <li><b>P1c 起会写一次租约</b>：{@code DrainCoordinator} 只做 {@code DRAINING → FLUSHED}
 *       的带 {@code OwnerEpoch} 条件更新；<b>不改 owner/epoch</b>（切主属控制面），
 *       超时/刷库失败都不上报 FLUSHED；</li>
 *   <li><b>以合服单元为原子</b>：同一单元内的区服共享同一份用户库分片，拆到两个进程就会有两个写者；</li>
 *   <li><b>加载失败要抛</b>：{@code PlacementSource#load()} 失败时不能返回空快照 ——
 *       由调用方保留上一份并计数，否则「控制面连不上」会表现成「所有单元突然无主」。</li>
 * </ul>
 *
 * <h2>依赖方向</h2>
 * 本包依赖 {@code zone.config} 的拓扑快照与 {@code db.runtime.Db}（资源库的租约读写）；
 * 反向只有组合根、路由与登录/写闸引用本包。它不依赖 engine / actor。
 */
package com.zyd.game.gameserver.zone.placement;
