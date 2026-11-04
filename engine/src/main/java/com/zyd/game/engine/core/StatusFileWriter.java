package com.zyd.game.engine.core;
import com.zyd.game.engine.api.core.Command;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.PrintWriter;

import com.zyd.game.engine.util.RuntimeUtil;

/**
 * 服务器状态文件写入器。
 * <p>
 * 将服务器的运行状态信息（端口号、进程PID）写入工作区目录下的文件，
 * 供外部监控脚本或运维工具读取。
 * <ul>
 *   <li>port.txt - TCP监听端口号</li>
 *   <li>pid.txt - 当前JVM进程PID</li>
 * </ul>
 * <p>
 * <b>为什么参数是"值"而不是 {@code EngineConfig}</b>：本类只用到两个值（端口、工作区目录），
 * 而 {@code EngineConfig} 在 {@code config} 包、并且它自己是个
 * {@link Command}（{@code config -> core}）。若这里直接收 {@code EngineConfig}，
 * 就形成 {@code core <-> config} 的包级双向依赖。按值注入之后依赖是单向的，
 * 且本类不再需要知道"配置从哪来"——由组合根（{@code GameServerEngine}）取值传进来。
 */
public class StatusFileWriter {

	public static void writePort(int tcpSeverPort, String workspacePath) throws FileNotFoundException {
		try (PrintWriter writer = new PrintWriter(new File(workspacePath + File.separator + "port.txt"))) {
			writer.print(String.valueOf(tcpSeverPort));
			writer.flush();
		}
	}

	public static void writePid(String workspacePath) throws FileNotFoundException {
		int pid = RuntimeUtil.getProcessId();
		try (PrintWriter writer = new PrintWriter(new File(workspacePath + File.separator + "pid.txt"))) {
			writer.print(String.valueOf(pid));
			writer.flush();
		}
	}
}