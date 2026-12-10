/**
 * <b>游戏服侧的战区接入</b>：把「战区快照」拉进本地缓存，供业务判断「某个服属于哪个战区」。
 *
 * <p><b>定位</b>：消费侧组合根。它只用到 {@code server-rpc} 的<b>查询面</b> —— 发布（写）在本进程里
 * 没有任何入口：写服务只在发布进程里 bind，游戏服即使拿到通道也调不到。
 *
 * <p><b>生命周期</b>：由 {@code com.zyd.game.gameserver.runtime.EngineRuntimeExtension} 的
 * {@code init()} / {@code destroy()} 转调（启动在 user 模块初始化之后、关闭在它之前）。
 * 默认<b>关闭</b>：{@code -Dcom.zyd.game.warzone.gameConfigPath} 未设置时不启动，只打一行 INFO。
 *
 * <p><b>边界（业务必须知道）</b>：
 * <ul>
 *   <li>启动<b>不保证</b>已就绪 —— 首轮拉取失败只记一条 WARN，角色继续按间隔重试。
 *       起活动前必须问 {@code WarZoneGameModule#readiness(long)}；</li>
 *   <li>本地没有覆盖该时刻的版本时，{@code snapshotAt} / {@code warZoneOf} <b>抛</b>
 *       {@code WarZoneNotPublishedException}，不会返回空战区 —— 「没有版本」与「不在任何战区」
 *       是两件后果完全不同的事；</li>
 *   <li>业务读的是<b>本地快照</b>，运行中不会因为发布而中途换版本（同一场活动用同一份）；
 *       新版本由后台刷新按间隔拉入。</li>
 * </ul>
 *
 * <p><b>并发</b>：模块对象不可变；读取方法转调角色，角色内部的缓存用 {@code ReentrantLock} 保护
 * （本模块禁用 {@code synchronized}）。刷新线程是 daemon，名为 {@code warzone-game-refresh}。
 */
package com.zyd.game.gameserver.warzone;
