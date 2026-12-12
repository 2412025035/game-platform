package com.zyd.game.engine.core;

import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;
import com.zyd.game.engine.api.log.EngineLogger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * 在工作区写入 {@code pid.txt} / {@code port.txt}，供外部监控与运维工具读取。
 *
 * <h2>本命令不负责“防止重复启动”</h2>
 * 过去的 {@code AvoidMultipleStartup} 还持有工作区 {@code .engine.lock} 排他文件锁，
 * 但“同一工作区”与“同一引擎对象”“同一监听端口”都没有必然关系：
 * 同目录换端口启动第二个实例会被误挡，不同目录抢同一个端口却挡不住。
 * 现在三项职责分开：
 * <ul>
 *   <li>同一引擎实例的重复 {@code start()}：由 {@link StartAttemptGate} 拒绝；</li>
 *   <li>跨进程的端口独占：由 {@code TransportManager} / 各传输端点在真实 {@code bind()} 时保证，
 *       绑定失败会指明端点、地址与排查方法；</li>
 *   <li>本命令：只写运行状态文件，不做互斥。</li>
 * </ul>
 *
 * <h2>同目录多实例的状态文件语义</h2>
 * 文件名仍是固定的 {@code pid.txt} / {@code port.txt}。若多个实例共用一个工作区，
 * 它们会覆盖同一组文件，最终内容是<b>最后一次写入者</b>的状态；这两个文件不是实例注册表，
 * 也不能用来判断“该目录是否已有进程在运行”。
 *
 * <h2>为什么参数是“取值器”而不是 {@code EngineConfig}</h2>
 * 本类只需要端口与工作区目录两个值，而 {@code EngineConfig} 在 {@code config} 包、
 * 并且它自己是个 {@link Command}。直接收 {@code EngineConfig} 会形成
 * {@code core <-> config} 的包级双向依赖；按值注入之后依赖是单向的，由组合根取值传进来。
 * <p>
 * 端口与工作区只有在 {@code CONFIG} 阶段执行后才可用。构造命令链时直接取值可能 NPE，
 * 因此用 {@link IntSupplier} / {@link Supplier} 把读取推迟到 {@link #_executeOnce()}
 * （{@link LifecycleStage#GUARD} 排在 {@link LifecycleStage#CONFIG} 之后）。
 */
public class RuntimeStatusFileCommand extends Command {

    private final IntSupplier portForStatusFile;
    private final Supplier<String> workspacePath;

    public RuntimeStatusFileCommand(IntSupplier portForStatusFile, Supplier<String> workspacePath) {
        this.portForStatusFile = portForStatusFile;
        this.workspacePath = workspacePath;
    }

    @Override
    public LifecycleStage stage() {
        return LifecycleStage.GUARD;
    }

    @Override
    protected void _executeOnce() throws Throwable {
        Path workspace = ensureWorkspaceDirectory(workspacePath.get());
        int port = portForStatusFile.getAsInt();
        try {
            StatusFileWriter.writePort(port, workspace.toString());
            StatusFileWriter.writePid(workspace.toString());
        } catch (IOException e) {
            throw new IllegalStateException("<RuntimeStatusFileCommand> 写入运行状态文件失败（工作区="
                    + workspace + "）：" + e, e);
        }
        EngineLogger.defaultLog.info("<RuntimeStatusFileCommand> 已写入 pid.txt/port.txt：dir={} configuredPort={}",
                workspace, port);
    }

    /**
     * 状态文件不持有需要释放的资源；回滚时也不删除它们，保持原有行为，
     * 让进程异常退出后仍能从最后一次写入的 PID / 端口排查现场。
     */
    @Override
    protected void _rollbackOnce() {
    }

    private static Path ensureWorkspaceDirectory(String workspace) {
        if (workspace == null || workspace.trim().isEmpty()) {
            throw new IllegalStateException("<RuntimeStatusFileCommand> 工作区目录为空：无法写入 pid.txt/port.txt。"
                    + "请检查 com.zyd.game.engine.workspaceConfigPath 的取值。");
        }
        Path dir = Path.of(workspace).toAbsolutePath().normalize();
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "<RuntimeStatusFileCommand> 无法创建工作区目录（工作区=" + dir + "）：" + e, e);
        }
        return dir;
    }
}
