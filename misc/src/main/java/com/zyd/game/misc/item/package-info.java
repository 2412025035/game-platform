/**
 * <b>通用物品系统</b>：货币与道具的持有、发放、扣减、转移。
 *
 * <h2>在模块图中的位置</h2>
 * 本包属于公共领域层（{@code misc}），供游戏服、GM、跨服共用：
 * <ul>
 *   <li>只认 {@code userId}，<b>不认识</b> engine / actor / mainserver 的 {@code User} / 单例；</li>
 *   <li>存储只认 {@code data-support} 的 {@link com.zyd.game.jdbc.Jdbc}，连接由组合根给；</li>
 *   <li>不建池、不声明驱动、不引日志实现。</li>
 * </ul>
 *
 * <h2>为什么它是「通用」的</h2>
 * 参考外部工程的做法（{@code zz.thing} / {@code zz.material}）：用一个统一抽象
 * （物品 = 类型 + 定义 id + 数量）承载货币、道具、经验，让<b>一次变更</b>可以同时包含多种物品，
 * 并在<b>写之前</b>把整批校验完。这样「发 100 金币 + 5 个道具」不会出现「金币到了、道具没到」。
 *
 * <h2>边界（缺一条就会变成玩法模块）</h2>
 * <ul>
 *   <li><b>不做</b>袋子 / 随机 / 保底 —— 那是玩法与运营配置；</li>
 *   <li><b>不做</b>溢出转邮件 —— 超出上限整笔拒绝，转成什么由业务决定；</li>
 *   <li><b>不做</b>幂等 —— 可靠发放要求「业务行 + 幂等键落在同一条 SQL」，
 *       见 {@code docs/reliable-delivery-design-2026-11-24.md}；</li>
 *   <li><b>不做</b>用户级锁 —— 调用方必须在该用户的串行上下文里执行。</li>
 * </ul>
 *
 * <h2>与外部参考实现的对应</h2>
 * <table><caption>概念对照</caption>
 *   <tr><th>外部</th><th>本包</th><th>差异</th></tr>
 *   <tr><td>{@code Thing}</td><td>{@link com.zyd.game.misc.item.Item}</td>
 *       <td>只做可累加持有物，不含武将/装备实例</td></tr>
 *   <tr><td>{@code ThingContext}</td><td>{@link com.zyd.game.misc.item.ItemChangeContext}</td>
 *       <td>用 {@code userId} 而不是 {@code User}；状态机保留</td></tr>
 *   <tr><td>{@code ThingService}</td><td>{@link com.zyd.game.misc.item.ItemService}</td>
 *       <td>同样「先校验后执行」；删掉邮件补发（属玩法）</td></tr>
 *   <tr><td>{@code ThingOpReason}</td><td>{@link com.zyd.game.misc.item.ItemChangeReason}</td>
 *       <td>字符串常量（可读），带格式校验</td></tr>
 * </table>
 */
package com.zyd.game.misc.item;
