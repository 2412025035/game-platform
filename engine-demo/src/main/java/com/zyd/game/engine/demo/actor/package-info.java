/**
 * 示例：<b>用户维度 actor 的回收接线</b>（"用户在线就不回收"）。
 *
 * <p>
 * <b>为什么放在 engine-demo</b>：这条接线属于<b>业务侧</b>（游戏服）的入口类，框架不提供"维度"
 * 这个概念（见 {@code archive/module-docs/actor-virtual/actor-stateful-design.md} §25.7：按维度注册规则
 * 与在线表曾被实现，因"6 个概念 / 722 行 / 业务侧零使用"被整体移除）。本包把它做成一个
 * <b>可编译、可跑、可抄</b>的示例，位置在消费方一侧 —— 与 {@code demo.metrics}
 * 同一个理由：示例必须是"外部怎么接"的样子。业务侧的完整接线见 {@code mainserver}。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.demo.actor.UserOnlineLifecycleEntry}
 * （入口类，覆写 {@code mailboxLifecyclePolicyOf} 与 {@code isSubjectRecyclable}）与
 * {@link com.zyd.game.engine.demo.actor.UserOnlineQuery}（"用户是否在线"这个业务事实的取数口）。
 *
 * <p>
 * <b>依赖方向</b>：只依赖 {@code com.zyd.game.actor} 的公开类型
 * （{@code ActorTypeEntry} / {@code ActorLifecyclePolicy} / {@code ActorSubjectOfflinePolicy} /
 * {@code ActorKey}）。它<b>不</b>触碰 {@code com.zyd.game.actor.internal} 下的任何东西 ——
 * 那一层没被 {@code module-info} 导出，业务侧也拿不到。这条限制是有意的：
 * 示例一旦依赖内部类型，抄进游戏服就编不过。
 */
package com.zyd.game.engine.demo.actor;
