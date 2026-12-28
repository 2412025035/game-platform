/**
 * <b>用户物品的写入侧</b>：库存聚合的仓储与写服务，只属于游戏服。
 *
 * <h2>为什么这一层不在公共层</h2>
 * 物品「是什么」是全角色共享的事实（类型、定义、数量、结果码，见 {@code com.zyd.game.misc.item}）；
 * 物品「谁能改」则只属于<b>拥有这个用户的那台游戏服</b>。把仓储放进公共层，等于让 GM、
 * 跨服、发布进程各自都能直接改玩家资产 —— 它们之间没有共享的用户级顺序，
 * 也就没有任何东西阻止两个进程各自通过上限校验再一起写超。
 *
 * <h2>本包的边界</h2>
 * <ul>
 *   <li>{@link com.zyd.game.gameserver.user.item.UserItemService} 是库存写入的唯一基础入口：
 *       先校验整批、再逐项写；单次更新不丢，跨物品不原子；命令记录提供按 commandId 的
 *       <b>成功结果判重</b>，未成功的命令可在修正条件后重新求值；</li>
 *   <li>落库模式：余额是<b>快照</b>（缓存权威、定时整行写回），命令记录与流水是<b>只追加日志</b>
 *       （入队后批量写、幂等）。模式与顺序由 {@code com.zyd.game.misc.storage} 与组合根决定；</li>
 *   <li>{@link com.zyd.game.gameserver.user.item.ItemStore} 只暴露「读持有 / 加 / 减」，
 *       不给「设置成某个值」——后者会把并发下的丢更新藏进调用方；</li>
 *   <li>调用方必须已经在<b>该用户的串行上下文</b>里（Actor / 会话 lane）。本包不加锁，
 *       也不假装线程安全；</li>
 *   <li>{@link com.zyd.game.gameserver.user.item.UserItemExchangeService} 放在这里，而不是
 *       玩法包：它<b>不持有任何玩法规则</b>（换什么、几换几都由调用方给），只把「扣一条 / 发一条」
 *       编排成可重试的业务操作，与 {@code UserItemService#transfer} 同类 —— 两者的正确性都取决于
 *       「命令身份由谁生成、重试时怎么认账」，这属于写侧知识，玩法包不该各写一套；</li>
 *   <li>不在这里做玩法：袋子、随机、邮件补发、活动领取都属于玩法或运营，
 *       它们产出一批物品后调用本包。</li>
 * </ul>
 *
 * <h2>与 GM / 跨服的关系</h2>
 * GM 与跨服<b>不编译依赖本包</b>。它们提交命令，由接收方（用户所有者）在本包里执行，
 * 再把结果与库存修订号回传。可靠发放（重试不重复）的前置条件见
 * {@code archive/plans/done/reliable-delivery-design-2026-11-24.md}。
 */
package com.zyd.game.gameserver.user.item;