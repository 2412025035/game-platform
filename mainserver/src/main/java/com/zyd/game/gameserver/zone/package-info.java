/**
 * 区服（Zone）与区服资源：区服对象、区服资源、监听器链。
 *
 * <p><b>定位</b>：区服是「用户归属」的载体 —— 登录要先拿到 {@code Zone}（拿不到就回 {@code PARAM_ERROR}），
 * 用户的踢人 / 在线记录都挂在区服上。对外入口是 {@code ZoneService}。
 *
 * <p><b>依赖方向</b>（实测）：依赖 {@code constant / log / scheduler / user}；
 * {@code user} 反向也依赖本包（{@code UserImpl.logout()} 会调 {@code Zone.logout}），
 * 这是一条<b>双向边</b>：新增跨包调用时先想清楚「区服状态由谁改」。
 *
 * <p><b>几个必须知道的约束</b>：
 * <ul>
 *   <li><b>「哪些区服属于本机」由 {@code ZoneResource.NodeId} 决定</b>（2026-12-02 改）：
 *       {@code LocalZoneMatcher.byNodeId} 比较「区服所属单元的 NodeId」与本进程的
 *       {@code -Dcom.zyd.game.nodeId}。旧口径「逐字比较 {@code Host:TCPSeverPort} 与
 *       {@code HostPort4MainServer}」已删除 —— 改一位端口曾让一个区服都不属于本机，
 *       登录回 {@code PARAM_ERROR(101)} 而日志干净（实测踩过）。节点的对外地址在资源库
 *       {@code nodeconfig}（{@code NodeDirectory}），与归属解耦；</li>
 *   <li><b>战区不在本包</b>：旧战区空骨架（策略工厂 / 覆盖核对 / 战区配置）已于 2026-12-01 删除，
 *       新战区由 {@code warzone} + {@code server-rpc} 模块承载；</li>
 *   <li>区服销毁顺序由 {@code ZoneManager} 管，与基础设施观察者的关闭顺序耦合
 *       （先排空用户，再销毁区服/连接池）。</li>
 * </ul>
 *
 * <p><b>并发</b>：区服（{@code Zone}）与合服单元（{@code ZoneResource}）都是「配置只读 + 一张
 * 在线用户表」——在线表是 {@code ConcurrentHashMap}，不需要额外加锁；配置对象在热更时整体替换，
 * 运行期对象通过 {@code volatile} 引用或从管理者按 id 读取，因此读路径不加锁。
 * 模块约定禁用 {@code synchronized}。
 *
 * <p>生命周期回调只有一个接口 {@link ZoneLifecycleListener}（全部 {@code default} 空实现），
 * 由 {@link ListenerNotifier} 统一广播：<b>单个监听器抛异常（含 {@code Error}）不会影响其它监听器</b>，
 * 就绪正序、销毁逆序。新增监听器<b>不需要</b>自己兜异常，但要知道「你的异常会被记录后吞掉」。
 */
package com.zyd.game.gameserver.zone;
