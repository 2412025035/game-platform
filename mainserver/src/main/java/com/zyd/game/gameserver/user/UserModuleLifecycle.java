package com.zyd.game.gameserver.user;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.user.addiction.UserAddictionKickOutScheduler;
import com.zyd.game.gameserver.user.cache.UserOfflineCacheCheckManager;
import com.zyd.game.gameserver.user.mark.UserMarkEventHandler;

/**
 * user 模块的<b>初始化 / 销毁顺序</b>：两个引擎的扩展（外部 {@link UserExtension}、
 * 自有 {@link UserRuntime}）都只调这里，顺序不再各写一份。
 *
 * <p><b>为什么必须只有一份</b>：这段顺序是踩出来的，不是随便排的 ——
 * <ul>
 *   <li>{@code HostPortConfig} 必须在 {@code UserHandler} 之前：登录路径要读 {@code Host:Port}
 *       （{@code UserLocationInfo} 写用户位置），没初始化就是 {@code null}；</li>
 *   <li>{@code UserManager} 必须在 {@code UserHandler} 之后：{@code UserHandler.init()} 注册的定时任务
 *       会碰到在线表；</li>
 *   <li>销毁是初始化的<b>严格逆序</b>：先停调度（{@code UserOfflineCacheCheckManager} /
 *       {@code ZoneOpenDayScheduler} / {@code UserAddictionKickOutScheduler}），再清用户表，
 *       最后撤 {@code HostPortConfig}。反了的话，调度线程会在表已经清空之后继续往里写。</li>
 * </ul>
 * 两份扩展各写一遍的后果不是「编译错」，而是「其中一个引擎上偶发 NPE / 定时任务报错」——
 * 那种现象通常会被读成引擎问题。所以这里集中，两个扩展只做「装端口 + 调本类」。
 *
 * <p><b>为什么不做成幂等</b>：引擎保证 {@code init()} 每进程一次（{@code Extension#_executeOnce}），
 * 重复初始化会让定时任务注册两遍（同一时刻跑两次），那是静默的重复执行。宁可让它不幂等，
 * 也不要让它看起来「可以随便调」。
 *
 * <p><b>并发</b>：只在引擎生命周期线程上被调用（单线程、单次）；本类不加锁。
 */
final class UserModuleLifecycle {

    private UserModuleLifecycle() {
    }

    /** 按依赖顺序初始化 user 模块。 */
    static void init() {
        // 登录提示文案的注册表：登录失败回包要用它把 int 文案 id 翻成中文。
        // 原先只有外部引擎的 MyRequestExecutor 调它，自有引擎上从来没登记过 ——
        // 表现是自有引擎的失败提示一律是 "unknown"（2026-11-16 核对）。外部路径删除后，
        // 这里是唯一的登记点，别再把它挪回某个引擎专属的类里。
        UserConstTextIdHelper.init();
        HostPortConfig.INSTANCE.init();
        UserHandler.instance.init();
        UserManager.instance.init();
        UserMarkEventHandler.INSTANCE.init();
        UserAddictionKickOutScheduler.instance.init();
        ZoneOpenDayScheduler.INSTANCE.init();
        UserOfflineCacheCheckManager.INSTANCE.init();
        MainLogger.defaultLog.info("<UserModuleLifecycle> user 模块初始化完成");
    }

    /** 逆序销毁；单步失败不打断其余步骤（关服时要把能收的都释放）。 */
    static void destroy() {
        destroyStep("UserOfflineCacheCheckManager", () -> UserOfflineCacheCheckManager.INSTANCE.destroy());
        destroyStep("ZoneOpenDayScheduler", () -> ZoneOpenDayScheduler.INSTANCE.destroy());
        destroyStep("UserAddictionKickOutScheduler", () -> UserAddictionKickOutScheduler.instance.destroy());
        destroyStep("UserMarkEventHandler", () -> UserMarkEventHandler.INSTANCE.destroy());
        destroyStep("UserManager", () -> UserManager.instance.destroy());
        destroyStep("UserHandler", () -> UserHandler.instance.destroy());
        destroyStep("HostPortConfig", () -> HostPortConfig.INSTANCE.destroy());
        destroyStep("UserConstTextIdHelper", () -> UserConstTextIdHelper.destroy());
        MainLogger.defaultLog.info("<UserModuleLifecycle> user 模块销毁完成");
    }

    /**
     * 单步销毁并就地捕获异常。
     *
     * <p>为什么不让异常穿出去：销毁是逆序的，第一步失败就中断，后面几步（尤其是
     * {@code UserManager} 的在线表清理）永远不会执行；而关服时「少收一步」的代价比「多打一条
     * ERROR」大得多。失败要带步骤名，否则日志里只有一条无定位的堆栈。
     */
    private static void destroyStep(String name, Runnable step) {
        try {
            step.run();
        } catch (Throwable t) {
            MainLogger.defaultLog.error("<UserModuleLifecycle> 销毁步骤失败，继续执行后续步骤。step={}", name, t);
        }
    }
}
