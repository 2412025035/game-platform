/**
 * 独立跨服进程宿主：把「一个玩法（purpose）的多个逻辑战区」装进一个进程，并按租约接活。
 *
 * <h2>本包回答的三个问题</h2>
 *
 * <ol>
 *   <li><b>这个组归不归我</b>：{@link com.zyd.game.crossserver.LeaseRegistry} 持有本地租约与代次，
 *       {@link com.zyd.game.crossserver.ShardedCrossServerRouter} 在每次入站时校验，
 *       不归自己就回 {@code NOT_OWNER}（调用方据此刷新路由，而不是重试同一台机器）。</li>
 *   <li><b>多个期次怎么共存</b>：{@link com.zyd.game.crossserver.FeatureRuntime} 按
 *       {@code snapshotVersion} 分槽；新期 {@code ACTIVE} 时旧期转 {@code DRAINING}（不再接新局、只跑结算），
 *       两期数据严格隔离 —— 这解决「换期必须重启进程」与「同一活动跨版本混算」。</li>
 *   <li><b>失去租约时怎么停</b>：续租失败到「本地提前自裁点」立即 {@code FENCE}（拒服 + 停刷库），
 *       早于控制面把租约颁给新主；正常交接则走 {@code DRAIN} → 刷库 → 上报 {@code FLUSHED}。</li>
 * </ol>
 *
 * <h2>为什么这里没有 SQL</h2>
 *
 * 本模块只做宿主编排：谁该装载哪个组、什么时候接活、什么时候停。业务状态怎么落库是各玩法自己的事
 * （设计 §6.2 / §8.2：高频交互不开显式事务，写模式由 {@code misc.storage} 表达）。
 *
 * <h2>并发</h2>
 *
 * 宿主本身多线程可见（gRPC 线程池 + 巡检线程 + 关服线程），互斥一律用显式
 * {@link java.util.concurrent.locks.ReentrantLock}，本模块不使用 {@code synchronized}
 * （仓库全局约定）。业务单元内部的串行化交给 {@link com.zyd.game.crossserver.CrossActorDispatcher}。
 */
package com.zyd.game.crossserver;
