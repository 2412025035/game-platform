package com.zyd.game.gameserver.module.room.runtime;

import com.zyd.game.gameserver.module.room.RoomPushLinks;
import com.zyd.game.gameserver.module.room.RoomTimerScheduler;
import com.zyd.game.misc.room.core.RoomType;
import com.zyd.game.misc.room.core.TimerScheduler;
import com.zyd.game.misc.room.runtime.RoomManager;

/**
 * <b>房间承载接口</b>：房间核心与运行时之间的边界（见设计 §14 决策 0）。
 *
 * <p>路径 A（本服内执行）与将来的路径 B（跨服执行）只在实现上不同：
 * 监听器与房间核心都只依赖本接口，不依赖「房间到底在哪个进程」。
 */
public interface RoomHost {

    /**
     * 本地执行器：提交进房间串行上下文（actor）。
     *
     * <p>返回值是 {@code (roomId, task) -> …} 的串行执行器；参数含义由
     * {@link RoomManager.RoomExecutor} 定义（房号 + 待执行任务）。
     *
     * @param actors 房间 actor 入口
     * @return 串行执行器
     */
    static RoomManager.RoomExecutor localExecutor(RoomActorRuntime actors) {
        return (roomId, task) -> actors.submit(roomId, task);
    }

    /**
     * 本地计时器工厂：到期任务投回房间 actor。
     *
     * @param actors 房间 actor 入口
     * @return 工厂
     */
    static TimerScheduler.Factory localTimers(RoomActorRuntime actors) {
        return roomId -> RoomTimerScheduler.onServerScheduler(roomId, (id, task) -> actors.submit(id, task));
    }

    /**
     * 本地推送出口工厂。
     *
     * @param server 引擎上下文
     * @return 工厂
     */
    static RoomManager.LinksFactory localLinks(com.zyd.game.engine.api.ServerContext server) {
        return (roomId, type) -> new RoomPushLinks(server);
    }

    /**
     * 不落库的结算端口（R1 默认）：只记日志。
     *
     * <p>真正的结算落库属于具体游戏（斗地主战绩表等），由游戏模块注入自己的端口。
     *
     * @return 端口
     */
    static RoomManager.SettlementPort loggingSettlementPort() {
        return fact -> com.zyd.game.gameserver.log.MainLogger.defaultLog.info(
                "<RoomSettlement> roundId={} roomId={} type={} summary={} participants={}",
                fact.roundId(), fact.roomId(), fact.roomTypeId(), fact.summary(),
                fact.participants().size());
    }

    /**
     * R1 的内置房间类型（调试 / 计数用）。
     *
     * @return 类型
     */
    static RoomType debugRoomType() {
        return new RoomType("room-debug", "counting", 2, 2, 0,
                java.util.Map.of("settlement", 30_000L, "offlineGrace", 60_000L));
    }
}
