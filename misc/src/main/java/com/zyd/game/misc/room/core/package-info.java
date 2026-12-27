/**
 * <b>通用房间框架的纯逻辑核心</b>（不依赖引擎、网络、数据库、真实时钟）。
 *
 * <p>这里只放能被单元测试直接驱动的东西：房间状态机（{@link Room}）、
 * 座位（{@link Seat}）、计时器代数
 * （{@link TimerScheduler} 端口）、观察者投影
 * （{@link GameView}）与游戏插件接口
 * （{@link GameHandler}）。
 *
 * <h2>为什么在 misc</h2>
 * 它是纯领域逻辑、无 IO，被游戏服与跨服进程共用（跨服房间是可预期的需求），
 * 所以放在公共领域层；推送与 actor 承载等进程相关实现留在各自的消费模块。
 *
 * <h2>并发约定</h2>
 * {@code Room} 不是线程安全的：它由房间 actor 的 mailbox 串行调用
 * （见 {@code docs/plans/todo/room-framework-design-2026-12-17.md} §4）。测试里单线程直接调用即可。
 *
 * <h2>为什么时钟与调度器是端口而不是静态调用</h2>
 * 超时、离线宽限、结算倒计时都依赖时间。把 {@code LongSupplier nowMillis} 与
 * {@link TimerScheduler} 注入进来，
 * 用例就能确定性地「拨表」与「手动触发定时器」，而不是 sleep。
 *
 * <h2>设计文档</h2>
 * {@code docs/plans/todo/room-framework-design-2026-12-17.md}。
 */
package com.zyd.game.misc.room.core;

import com.zyd.game.misc.room.core.GameHandler;
import com.zyd.game.misc.room.core.GameView;
import com.zyd.game.misc.room.core.Room;
import com.zyd.game.misc.room.core.Seat;
import com.zyd.game.misc.room.core.TimerScheduler;
