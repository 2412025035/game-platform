package com.zyd.game.engine.core;
import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;
import com.zyd.game.engine.api.log.EngineLogger;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * 防止同一个工作区里同时跑两个引擎实例。
 *
 * <h2>判据（2026-12-04 改：端口探测 → 工作区文件锁）</h2>
 * 过去这里用「绑定 {@code tcpServerPort}」判断是否重复启动，有两个实际缺陷：
 * <ul>
 *   <li><b>配了 {@code transportEngines} 之后 {@code tcpServerPort} 根本不生效</b>（端点各自决定端口），
 *       于是两个用不同端点端口、却恰好共用同一个默认 {@code tcpServerPort} 的实例会互相误判；</li>
 *   <li><b>{@code port: 0}（OS 分配）时它绑一次 0 立刻释放</b>，什么也挡不住；而且
 *       「探测释放」到 {@code TransportManager} 真正 bind 之间还有一段 TOCTOU 窗口。</li>
 * </ul>
 * 现在改为在<b>工作区目录</b>下对 {@code .engine.lock} 取排他文件锁：同一进程内第二次 {@code tryLock}
 * 会抛 {@link OverlappingFileLockException}，跨进程则返回 {@code null} —— 两者都按「已有实例在运行」处理。
 * 锁在 {@link #_rollbackOnce()} 释放（进程退出时操作系统也会释放）。
 * <p>
 * <b>端口冲突不再由本类负责</b>：那是 {@code TransportManager} 在 bind 时报告的事，
 * 而且它现在会点名「是哪个端点、哪个地址、怎么排查」。
 *
 * <h2>状态文件</h2>
 * {@code pid.txt} 照常写；{@code port.txt} 写的是「这个实例对外提供服务的第一个端口」——
 * 由组合根按配置算好传进来（配了 {@code transportEngines} 时取第一个端点，否则取 {@code tcpServerPort}），
 * 不再把已经不生效的 {@code tcpServerPort} 当成真实端口写出去。
 *
 * <h2>为什么参数是"取值器"而不是 {@code EngineConfig}</h2>
 * 本类只用到端口与工作区目录两个值，而 {@code EngineConfig} 在 {@code config} 包、
 * 并且它自己是个 {@link Command}。直接收 {@code EngineConfig} 会形成 {@code core <-> config}
 * 的包级双向依赖；按值注入之后依赖是单向的，由组合根取值传进来。
 * <p>
 * <b>为什么是 {@link IntSupplier} / {@link Supplier} 而不是两个值</b>：命令链在<b>引擎构造期</b>装配，
 * 而端口/工作区只有 {@code CONFIG} 阶段执行后才可用。传值会 NPE（实测踩过），
 * 传取值器则把读取推迟到 {@link #_executeOnce()}（{@link LifecycleStage#GUARD} 排在
 * {@link LifecycleStage#CONFIG} 之后）。
 *
 * <h2>并发约定</h2>
 * {@link #_executeOnce()} 与 {@link #_rollbackOnce()} 分别在启动线程与关闭线程上执行，
 * 但 {@link Command} 的单次语义保证它们不会并发；{@code lock} / {@code lockChannel} 只在
 * 这两处读写，不需要额外同步。
 */
public class AvoidMultipleStartup extends Command {

    /** 工作区里的锁文件名。 */
    static final String LOCK_FILE_NAME = ".engine.lock";

    private final IntSupplier portForStatusFile;
    private final Supplier<String> workspacePath;

    /** 持有中的锁；{@code null} = 未获取。 */
    private FileLock lock;
    /** 持有中的通道；与 {@link #lock} 成对。 */
    private FileChannel lockChannel;

    public AvoidMultipleStartup(IntSupplier portForStatusFile, Supplier<String> workspacePath) {
        this.portForStatusFile = portForStatusFile;
        this.workspacePath = workspacePath;
    }

    @Override
    public LifecycleStage stage() {
        return LifecycleStage.GUARD;
    }

    @Override
    protected void _executeOnce() throws Throwable {
        String workspace = workspacePath.get();
        Path lockPath = acquireLock(workspace);
        try {
            StatusFileWriter.writePort(portForStatusFile.getAsInt(), workspace);
            StatusFileWriter.writePid(workspace);
        } catch (Throwable t) {
            // 写状态文件失败也必须把锁还回去：否则这个实例自己没起来，
            // 却把下一次启动挡在门外（现象是「重启永远说已有实例在运行」）。
            releaseLock();
            throw t;
        }
        EngineLogger.defaultLog.info("<AvoidMultipleStartup> 已获取工作区独占锁：{}", lockPath);
    }

    @Override
    protected void _rollbackOnce() {
        releaseLock();
    }

    /**
     * 在工作区目录上取排他锁。
     *
     * @param workspace 工作区目录（{@code com.zyd.game.engine.workspaceConfigPath} 的父目录）
     * @return 锁文件路径（日志用）
     * @throws IllegalStateException 同一工作区已有实例在运行，或锁文件无法创建
     */
    private Path acquireLock(String workspace) {
        if (workspace == null || workspace.trim().isEmpty()) {
            throw new IllegalStateException("<AvoidMultipleStartup> 工作区目录为空：无法判断是否已有同工作区的实例在运行。"
                    + "请检查 com.zyd.game.engine.workspaceConfigPath 的取值。");
        }
        Path lockPath;
        FileChannel channel;
        try {
            Path dir = Path.of(workspace).toAbsolutePath().normalize();
            Files.createDirectories(dir);
            lockPath = dir.resolve(LOCK_FILE_NAME);
            channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        } catch (IOException e) {
            throw new IllegalStateException("<AvoidMultipleStartup> 无法创建/打开工作区锁文件（工作区=" + workspace + "）：" + e, e);
        }

        FileLock acquired;
        try {
            acquired = channel.tryLock();
        } catch (OverlappingFileLockException e) {
            closeQuietly(channel);
            throw alreadyRunning(lockPath, e);
        } catch (IOException e) {
            closeQuietly(channel);
            throw new IllegalStateException("<AvoidMultipleStartup> 锁定工作区失败（锁文件=" + lockPath + "）：" + e, e);
        }
        if (acquired == null) {
            closeQuietly(channel);
            throw alreadyRunning(lockPath, null);
        }
        this.lockChannel = channel;
        this.lock = acquired;
        return lockPath;
    }

    private static IllegalStateException alreadyRunning(Path lockPath, Throwable cause) {
        return new IllegalStateException("<AvoidMultipleStartup> 工作区 " + lockPath.getParent()
                + " 已有正在运行的引擎实例（独占锁 " + lockPath + " 被占用）。"
                + "同一个工作区只允许一个实例：请先停掉已有实例，或给本次启动使用不同的工作区"
                + "（com.zyd.game.engine.workspaceConfigPath 的父目录）。", cause);
    }

    private void releaseLock() {
        FileLock currentLock = this.lock;
        FileChannel currentChannel = this.lockChannel;
        this.lock = null;
        this.lockChannel = null;
        if (currentLock != null) {
            try {
                currentLock.release();
            } catch (IOException e) {
                EngineLogger.shutdownLog.warn("<AvoidMultipleStartup> 释放工作区锁失败（进程退出时会由操作系统释放）", e);
            }
        }
        closeQuietly(currentChannel);
    }

    private static void closeQuietly(FileChannel channel) {
        if (channel == null) {
            return;
        }
        try {
            channel.close();
        } catch (IOException e) {
            EngineLogger.shutdownLog.warn("<AvoidMultipleStartup> 关闭工作区锁文件失败", e);
        }
    }
}
