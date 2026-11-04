/**
 * 战区<b>刷新与预加载</b>：游戏服「发布之后怎么知道」以及「生效时刻到了能不能用」。
 *
 * <p><b>定位</b>：本包只做两件与部署形态无关的事 ——
 * <ul>
 *   <li><b>拉取</b>（{@link com.zyd.game.misc.warzone.sync.WarZoneSync}）：从
 *       {@link com.zyd.game.misc.warzone.sync.WarZoneSnapshotSource} 把<b>最新版本</b>
 *       （可以是未来才生效的）取进本地缓存。源可以是进程内的查询实现
 *       （{@link com.zyd.game.misc.warzone.sync.QuerySnapshotSource}），
 *       也可以是跨进程的 gRPC 客户端（由 {@code server-rpc} 提供适配）；</li>
 *   <li><b>就绪判定</b>（{@link com.zyd.game.misc.warzone.sync.WarZoneNodeCache}）：
 *       本地缓存能不能回答某个时刻的归属，答不了要<b>明确说缺什么</b>，而不是退回旧版本或自己现算。</li>
 * </ul>
 *
 * <p><b>为什么是「拉取」而不是「服务端推送」</b>：发布角色与查询角色可能是<b>两个进程</b>
 * （任务书 §8.4 建议一个受控发布角色，可装配在 GM / 管理进程）。服务端推送只覆盖
 * 「查询服务就是发布进程」这一种部署，其余部署下照样要回落到拉取 —— 于是会出现两套语义
 * （推送覆盖的与拉取覆盖的不一样），而「节点错过通知」正是任务书 §8.5 要防的。
 * 拉取对两种部署都成立，推送将来可以作为「让拉取更快发生」的优化叠在上面，
 * 不改变本包的调用面。
 *
 * <p><b>本包不读时钟、不启线程</b>：{@code atMs} 由调用方显式传，「多久拉一次」由部署方决定
 * （任务书 W03 剩余的调度器落地形态）。本包只保证「同一份输入得到同一份结论」，
 * 用例因此不需要 sleep。
 *
 * <p><b>与 {@code warzone.publish} 的分工</b>：那边是写入侧（版本号由存储分配、乐观锁），
 * 这边是<b>只读</b>侧 —— 本包没有任何写入 API，也不碰仓储。
 *
 * <p><b>并发</b>：{@link com.zyd.game.misc.warzone.sync.WarZoneNodeCache} 可被多线程共享
 * （内部用 {@code ReentrantLock}，本仓库禁用 {@code synchronized}）；
 * {@link com.zyd.game.misc.warzone.sync.WarZoneSync} 无状态。
 */
package com.zyd.game.misc.warzone.sync;
