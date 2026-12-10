/**
 * 事件总线与事件类型：{@code EventBus}、{@code LocalEventBus} 以及跨模块共享的事件。
 *
 * <p><b>定位</b>：进程内的事件分发，<b>只有同步一种</b>：{@code post()} 在<b>调用线程</b>上
 * 按优先级依次执行订阅者。外部实现里的「异步总线」与「事件监控采样」从未被使用，
 * 已随外部构件一起删除（2026-11-19）。
 *
 * <p><b>依赖方向</b>：依赖 {@code log}；{@code user} 反向依赖本包
 * （登录/注销/行为事件都是 post 出来的），这是一条<b>双向边</b>。
 * 事件类型按「谁的事件」拆到子包（{@code event.user}、{@code event.zone}），共享基类留在这里。
 *
 * <p><b>必须知道的边界</b>：
 * <ul>
 *   <li><b>订阅者抛异常不会回滚发布方的状态</b>：{@code post()} 返回时状态已经改完了。
 *       所以「保存」这类不可丢的动作不要只依赖事件订阅者，见 {@code UserHandler.onUserLogout} 的说明；</li>
 *   <li><b>优先级</b>：{@code @Subscribe(priority=...)} 数值大的先执行
 *       （{@code UserHandler.onUserLogin} 用 {@code Byte.MAX_VALUE} 保证「先记在线状态，再发响应」）；</li>
 *   <li><b>{@code EventPriority.LOWEST} 已修正</b>：2026-11-19 起是 {@code Byte.MIN_VALUE}
 *       （原值是 {@code Byte.MAX_VALUE}，与 {@code HIGHEST} 相同，属笔误）；全仓 0 处引用，无兼容风险；</li>
 *   <li>订阅者跑在发布方线程上（会话 IO 线程 / 请求执行线程），<b>阻塞操作会直接拖慢那条链路</b> ——
 *       需要异步就在订阅者里自己投递线程池，不要在总线上加异步模式。</li>
 * </ul>
 */
package com.zyd.game.gameserver.event;
