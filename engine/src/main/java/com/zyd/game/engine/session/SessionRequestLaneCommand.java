package com.zyd.game.engine.session;

import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.core.LifecycleStage;
import com.zyd.game.actor.ActorRuntimeControl;

/**
 * 会话请求通道的生命周期命令，占据原 {@code threadpool.MultiWorkers} 在命令链中的位置。
 * <p>
 * 定位：把"启动时登记会话模块"和"关服时排空并关闭 actor runtime"收进命令链，
 * 使启动/关闭顺序仍由 {@link com.zyd.game.engine.core.ListCommand} 统一决定（逆序关闭）。
 * <p>
 * <b>为什么关闭要放在这个位置</b>（命令链第 8 位，紧接 messageHandlerFactory、在 transportManager 之前）：
 * 逆序关闭得到 transportManager → messageHandlerFactory → 本命令 → extensionManager，
 * 即"先停收（传输层）→ 再排空（actor）→ 最后关下游（扩展/DB/RMI）"。
 * 顺序反了会有两种坏结果：排空时下游已关（消息体里访问 DB 直接失败），
 * 或下游关闭时 actor 仍在跑（关服 passivation 写不进去）。
 * <p>
 * <b>代价（使用者必须知道）</b>：本命令执行后 actor runtime 进入不可逆关闭态，
 * 之后 {@code extensionManager} 等后续组件的 rollback 里<b>不能再向 actor 提交</b>，
 * 提交会失败。若某个扩展需要在自身 rollback 里通过 actor 落库，必须把它挪到本命令之前关闭。
 */
public class SessionRequestLaneCommand extends Command {

    @Override
    public LifecycleStage stage() {
        return LifecycleStage.REQUEST_LANE;
    }

    @Override
    protected void _executeOnce() {
        SessionRequestLane.bootstrap();
        EngineLogger.defaultLog.info("<SessionRequestLaneCommand> session request lane ready, module={}", SessionRequestLane.MODULE);
    }

    @Override
    protected void _rollbackOnce() {
        EngineLogger.defaultLog.info("<SessionRequestLaneCommand> shutting down actor runtime (drain must-consume messages)...");
        ActorRuntimeControl.shutdownGracefully();
        EngineLogger.defaultLog.info("<SessionRequestLaneCommand> actor runtime shutdown done");
    }
}
