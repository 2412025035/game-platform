package com.zyd.game.engine.core;
import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;

import com.zyd.game.engine.Version;
import com.zyd.game.engine.api.log.EngineLogger;

/**
 * 服务器启动/关闭标志打印命令：启动时打 "Hello GameServerEngine!"，关闭时打 "See U later!"。
 *
 * <p>
 * <b>为什么在 {@code core} 而不是 {@code log}</b>：它本身是个 {@link Command}（启动期的动作），
 * 只是<b>输出</b>走日志出口。放进 {@code log} 会让那个包反向依赖 {@code core}，
 * 与"日志出口是最低层"这条约束冲突（见 {@code EngineLogger} 的类注释）。
 *
 * <p>
 * <b>阶段</b>：{@link LifecycleStage#PRESENTATION} —— 放在最后：启动横幅要等各组件都就绪
 * 再打，否则"打印成功"之后还可能失败；关闭横幅则要等所有组件都回滚完。
 */
public class StartupBanner extends Command {

    @Override
    public LifecycleStage stage() {
        return LifecycleStage.PRESENTATION;
    }

    @Override
    protected void _executeOnce() throws Throwable {
        EngineLogger.defaultLog.info("Hello GameServerEngine! version:{}", Version.VERSION);
    }

    @Override
    protected void _rollbackOnce() {
        EngineLogger.defaultLog.info("See U later! version:{}", Version.VERSION);
        EngineLogger.shutdownLog.info("shutdown over! version:{}", Version.VERSION);
    }
}
