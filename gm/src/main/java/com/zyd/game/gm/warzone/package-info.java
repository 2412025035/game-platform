/**
 * <b>GM 战区与承载分片工作台</b>（P4-3）：版本查看、承载看板、承载方案发布、手工切主。
 *
 * <h2>接口一览</h2>
 * <ul>
 *   <li>{@code GET /api/gm/warzone/{purpose}/versions} —— 最近发布的战区版本与分组；</li>
 *   <li>{@code GET /api/gm/warzone/{purpose}/placement?snapshotVersion=N} —— 承载看板
 *       （方案 + 节点目录 + 租约，三者放一张视图是因为页面要同时回答「归谁 / 那台机器活着吗 /
 *       租约何时到期」）；</li>
 *   <li>{@code GET /api/gm/warzone/nodes?pool=} —— 节点目录；</li>
 *   <li>{@code GET /api/gm/warzone/leases?nodeId=} —— 某节点的租约；</li>
 *   <li>{@code POST /api/gm/warzone/{purpose}/placement} —— 发布承载方案（带原因，进审计）；</li>
 *   <li>{@code POST /api/gm/warzone/{purpose}/{snapshotVersion}/shards/{groupIndex}/switchover} ——
 *       手工切主；{@code force=true} 是应急强切。</li>
 * </ul>
 *
 * <h2>状态码口径</h2>
 * 参数不合法 400；该版本还没有承载方案 404；控制面拒绝（乐观锁冲突等）走 <b>200 + 结论体</b>
 * （{@code published=false} / {@code accepted=false}）。冲突是可预期结果，映射成 5xx 会让运维
 * 以为控制面挂了，而正确动作是「刷新页面后按新版本重试」。
 *
 * <h2>它不做什么</h2>
 * 不持有控制面库连接，也不自己算划分：查询走控制面的 gRPC（{@code warzone} / {@code placement}），
 * 写操作转调 {@code PlacementControlClient}。这样「谁改了、改了什么」只有一处权威
 * （{@code cross_placement_publication} / {@code cross_shard_lease}），GM 侧不会出现第二份状态。
 * 摘要与差异由 {@code PlacementPlan.rebuild} 按计算器同一口径重算 —— 页面传来的内容不参与摘要，
 * 否则「页面上的差异」与「发布记录里的差异」会变成两套算法。
 *
 * <h2>身份只来自认证会话</h2>
 * 写操作的 operator 由 {@code Authentication} 产生，不接受请求体里的身份：请求体里的身份不可信，
 * 让它进审计等于「审计里写着某人批的，而其实不是他」。匿名 / 未认证一律 403。
 *
 * <h2>为什么默认关闭</h2>
 * 与仓库「能力默认关闭」同一条：没配 {@code gm.warzone.control.host} 时接口不注册（404），
 * 而不是「接口在、点下去静默什么都不做」。反过来，配了就必须生效：缺 host/port 直接启动失败。
 *
 * <h2>审计</h2>
 * 每个请求由既有的 {@code AuditFilter} 记录（操作员、路径、状态码、耗时）；
 * 写操作另外把 reason 与 operator 一起送到控制面，落进不可变的发布 / 租约记录。
 */
package com.zyd.game.gm.warzone;
