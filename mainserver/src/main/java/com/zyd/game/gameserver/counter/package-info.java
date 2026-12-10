/**
 * 计数器：{@code CounterProvider} 把各种计数器登记到 {@code CounterFacadeManager}。
 *
 * <p><b>定位</b>：全局唯一的计数器入口（单例）。两类后端：
 * <b>Redis 计数器</b>（{@code RedisCounter_<counter>}，给高频/可丢的计数用）与
 * <b>DB 计数器</b>（{@code DbCounter_<name>}，落在各自的 {@code C_*} 表里，给「不能丢」的序列用）。
 *
 * <p><b>依赖方向</b>（实测）：依赖 {@code config} 与 {@code redis}；由 {@code config} 的初始化链拉起。
 *
 * <p><b>必须知道的边界</b>：
 * <ul>
 *   <li><b>名字骗人</b>：{@code getConfigDbCounter()} 是 <b>DB</b> 计数器（表 {@code C_Counter}），
 *       不是 Redis —— 名字里的 Config 指的是它挂在配置库组上。踩过一次：以为读的是 Redis，
 *       于是把「读到的旧值」判成了并发缺陷；</li>
 *   <li>读方法的返回值语义要看清：{@code getLong} 读不到返回什么由实现决定，
 *       {@code UserLoginParam4Test} 的建号逻辑里就靠 {@code <= 0} 判「还没建过」—— 改实现前先看调用方；</li>
 *   <li>计数器只保证「单调/可自增」，不保证跨库事务性；需要「读-判-写」原子性的场景要自己做单飞
 *       （实例见 {@code user/TestAccountResolveCache}）。</li>
 * </ul>
 */
package com.zyd.game.gameserver.counter;
