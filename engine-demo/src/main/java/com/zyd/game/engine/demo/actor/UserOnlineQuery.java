package com.zyd.game.engine.demo.actor;

/**
 * <b>"这个用户现在是否在线"</b>的业务取数口 —— 框架不认识"在线"，所以由业务提供。
 *
 * <p>
 * <b>为什么是一个接口而不是让示例直接查某个单例</b>：判据的来源在不同服务端完全不同
 * （会话表、心跳时间戳、登录态缓存、Redis 位图……）。把它抽成接口之后，
 * 入口类（{@link UserOnlineLifecycleEntry}）只依赖"能回答一个是非题"，
 * 抄进游戏服时替换实现即可，不必改入口类。
 *
 * <p>
 * <b>实现时必须遵守的一条硬约束</b>：{@link #isOnline(long)} 在<b>共享回收线程</b>上同步执行
 * （控制面定时池只有 2 个线程，服务所有 runtime 档位）。所以它必须是<b>非阻塞的本地查询</b> ——
 * 一次查库 / RPC 会拖住所有档位的回收与看门狗，表现是"所有 actor 都不再被回收"，
 * 而日志里只有扫描变慢的迹象。
 *
 * <p>
 * <b>并发约定</b>：会被回收线程反复调用，实现必须线程安全。
 */
@FunctionalInterface
public interface UserOnlineQuery {

    /**
     * 该用户现在是否在线。
     *
     * @param userId 用户 id（就是该 actor 的 {@code ActorKey.id()}，见 {@link UserOnlineLifecycleEntry}）
     * @return true = 在线（<b>不回收</b>其用户维度 actor）；false = 离线（允许回收）
     */
    boolean isOnline(long userId);
}
