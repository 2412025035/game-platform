/**
 * GM 管理端的根包：组合根（{@link com.zyd.game.gm.GmApplication}）与各子包的登记处。
 *
 * <h2>模块边界</h2>
 *
 * GM 是一个<b>独立进程</b>，不依赖 {@code mainserver} / {@code engine} / {@code engine-api} /
 * {@code windowbench} 的任何实现。它认识的东西只有三类：
 *
 * <ul>
 * <li>共享值对象与定义：{@code misc}（{@code com.zyd.game.misc}）；</li>
 * <li>进程间调用的契约与客户端：{@code server-rpc}（只经它请求业务事实）；</li>
 * <li>GM 自己的管理库（操作员、权限、审批、操作记录）。</li>
 * </ul>
 *
 * <p>这条边界是编译期约束，也是权限约束的一半：GM 拿不到用户物品库的写凭据。
 * GM 能踢人、能查库存，是因为它在接收方那里被授权，不是因为它能直接改数据。
 *
 * <h2>为什么不和游戏服共用一个 Web 入口</h2>
 *
 * 管理面的故障域必须与玩家面分开：GM 页面报错、重启、被扫描都不应该影响登录与战斗。
 * 反过来，GM 停机时玩家照常上线，只是没人能管理 —— 这是可接受的降级。
 *
 * <h2>并发约定</h2>
 *
 * 本模块的并发模型由 Spring 的请求线程池决定（每个请求一个线程，Web 线程不共享可变状态）。
 * 需要跨请求状态时由具体服务显式声明（例如带 TTL 的缓存），不要把状态放在 controller 的字段里。
 */
package com.zyd.game.gm;
