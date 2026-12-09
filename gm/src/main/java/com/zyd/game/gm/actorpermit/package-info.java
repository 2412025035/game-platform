/**
 * <b>actor 额度扩容记录的只读查询</b>（表 {@code platform_gm.actor_permit_expansion_log}）。
 *
 * <h2>为什么 GM 只有读</h2>
 * 扩容的判据（本周期 {@code denied > 0}）只有运行 actor 的游戏进程里有；GM 侧没有这份数据。
 * 若允许 GM 改额度，就会出现「人工值」与「自动值」两个写者互相覆盖，而且改动无法追溯到某次观测。
 * 所以联动方向只有一个：游戏服决定并执行扩容 → 写这张表 → GM 只读展示。
 *
 * <h2>为什么复用审计库的连接池</h2>
 * 这张表与 {@code gm_audit_log} 同在 {@code platform_gm}，GM 只有一个运营库。
 * 为「读一张表」再开一个池没有收益，反而多一份凭据与一份要关的资源。
 * 条件也随之继承：{@code gm.audit.enabled=false}（没有运营库）时本接口不存在，
 * 访问得到 404 —— 那表示「这个部署没开运营库」，不是「接口写错」。
 *
 * <h2>边界</h2>
 * 参数规范化全部在 {@code PermitExpansionEventQuery#of} 里（limit 夹紧、跨度上限、
 * 偏移非负），控制器只负责把 {@link IllegalArgumentException} 翻成 400。
 */
package com.zyd.game.gm.actorpermit;
