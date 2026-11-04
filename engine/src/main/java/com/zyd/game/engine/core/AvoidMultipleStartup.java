package com.zyd.game.engine.core;
import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * 防止同一配置的进程多次启动。
 * <p>
 * 启动时尝试绑定配置的端口，若端口已被占用则说明同配置的进程已在运行，抛出异常阻止重复启动。
 * 关闭时释放端口绑定（无操作：{@link ServerSocket} 随 try-with-resources 关闭）。
 * <p>
 * <b>为什么参数是"取值器"而不是 {@code EngineConfig}</b>：本类只用到端口与工作区目录两个值，
 * 而 {@code EngineConfig} 在 {@code config} 包、并且它自己是个 {@link Command}
 * （{@code config -> core}）。直接收 {@code EngineConfig} 会形成 {@code core <-> config}
 * 的包级双向依赖；按值注入之后依赖是单向的，由组合根（{@code GameServerEngine}）取值传进来。
 * <p>
 * <b>为什么是 {@link IntSupplier} / {@link Supplier} 而不是两个值</b>：
 * 命令链是在<b>引擎构造期</b>装配的，而端口只有 {@code CONFIG} 阶段执行后才可用
 * （{@code EngineConfig.engineConfig} 在它的 {@code _executeOnce()} 里才绑定）。
 * 传值就等于在构造期读配置，会 NPE（实测：{@code new GameServerEngine()} 直接抛
 * {@code Cannot invoke EngineConfigYaml.getTcpServerPort() because this.engineConfig is null}）；
 * 传取值器则把读取推迟到 {@link #_executeOnce()}，本阶段排在 {@code CONFIG} 之后，
 * 语义与"直接持有 {@code EngineConfig}"一致。
 */
public class AvoidMultipleStartup extends Command {

	private final IntSupplier tcpSeverPort;
	private final Supplier<String> workspacePath;

	public AvoidMultipleStartup(IntSupplier tcpSeverPort, Supplier<String> workspacePath) {
		this.tcpSeverPort = tcpSeverPort;
		this.workspacePath = workspacePath;
	}

	@Override
	public LifecycleStage stage() {
		return LifecycleStage.GUARD;
	}

	@Override
	protected void _executeOnce() throws Throwable {
		int port = tcpSeverPort.getAsInt();
		String workspace = workspacePath.get();
		// 利用端口是否占用判断是否多次启动
		try (ServerSocket serverSocket = new ServerSocket()) {
			serverSocket.bind(new InetSocketAddress(port));
			StatusFileWriter.writePort(port, workspace);
			StatusFileWriter.writePid(workspace);
		}
	}

	@Override
	protected void _rollbackOnce() {
	}

}
