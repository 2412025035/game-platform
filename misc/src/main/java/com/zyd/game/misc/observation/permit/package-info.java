/**
 * <b>actor 额度扩容事实的落库与只读查询</b>（表 {@code platform_gm.actor_permit_expansion_log}）。
 *
 * <h2>为什么在这里，而不是在 actor 模块</h2>
 * {@code actor-virtual} / {@code actor-pool} 的定位是「谁都可以依赖、它不依赖谁」，
 * 它们连日志实现都只经 slf4j 门面 —— 让它们依赖 JDBC 会把「底层架构包」变成「带存储的框架」。
 * 所以 actor 侧只提供 {@code ActorPermitExpansionListener} 回调，真正落库在本包，
 * 由各角色的组合根接线（游戏服写、GM 读）。
 *
 * <h2>为什么是 APPEND-ONLY + 异步</h2>
 * 扩容事实是「已经发生过的事」，不会被改写，也不参与任何业务判定 —— 正合 APPEND-ONLY：
 * 入队、批量 INSERT、失败重试都不影响正确性。它发生的频率极低（一次扩容一条，
 * 且同一模块两次扩容之间至少隔一个上报周期），所以这里<b>不做本地磁盘 outbox</b>：
 * 队列满即丢弃并计数 —— 观测数据丢几条远好过让上报线程阻塞在磁盘 I/O 上
 * （那会让所有观测一起停摆）。
 *
 * <h2>读写方</h2>
 * <ul>
 *   <li><b>写</b>：游戏服（{@code mainserver}）注册 {@code ActorPermitExpansionListener} 后写入；</li>
 *   <li><b>读</b>：GM（{@code gm} 的只读接口）。GM <b>不</b>反向改额度：
 *       扩容判据（{@code denied > 0}）只有游戏进程里有，让 GM 写会让两个写者互相覆盖。</li>
 * </ul>
 *
 * <h2>边界</h2>
 * <ul>
 *   <li>本包<b>不认识 actor</b>：行类型是中性 record，映射由组合根做（避免 misc 反向依赖 actor）；</li>
 *   <li>本包<b>不接线</b>：谁调 {@code append}、何时 close，由组合根决定；</li>
 *   <li>本包<b>不做数据清理</b>：保留期由部署方按 {@code Idx_Time} 归档（与 {@code gm_audit_log} 同一约定）。</li>
 * </ul>
 */
package com.zyd.game.misc.observation.permit;
