package com.zyd.game.gameserver.admin;

import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.gameserver.log.MainLogger;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.Arrays;
import java.util.List;

class AdminHandler_Shell extends AdminHandler {

	public AdminHandler_Shell(String description) {
		super(description);
	}

	@Override
	public void handleEvent(AdminRequestEvent event) throws Throwable {
		Session session = event.session;
		String[] cmdArgs = event.cmdArgs;
		if (cmdArgs == null || cmdArgs.length == 0) {
			String message = "no command! cmdAgs is null or length is zero!";
			sendAdminResponse(AdminResultCode.UNKNOWN_CMD, message, session);
			return;
		}
		List<String> commandArgs = Arrays.asList(cmdArgs);
		// 启进程执行脚本
		ProcessBuilder pb = new ProcessBuilder(commandArgs);
		Process process = pb.start();
		// 启线程，用于获取输入流的信息，并重定向到logger
		// 如果不这么做，可能导致当前线程在waitFor处死锁！
		StreamGobblerThread thread4Info = new StreamGobblerThread("AdminHandler_Shell-StreamGobbler-Info", process.getInputStream(), "utf-8");
		StreamGobblerThread thread4Error = new StreamGobblerThread("AdminHandler_Shell-StreamGobbler-Error", process.getErrorStream(), "utf-8");
		thread4Info.setDaemon(true);
		thread4Error.setDaemon(true);
		thread4Info.start();
		thread4Error.start();
		int exitCode = process.waitFor();
		if (exitCode != 0) {
			String message = String.format("execute cmd fail! cmd=%s exitCode=%s%ninfo:%s%nerror:%s%n", Arrays.toString(cmdArgs), exitCode,
					thread4Info.logBuilder.toString(), thread4Error.logBuilder.toString());
			sendAdminResponse(AdminResultCode.EXECUTE_FAIL, message, session);
		} else {
			String message = String.format("execute cmd suc! cmd=%s exitCode=%s%ninfo:%s%nerror:%s%n", Arrays.toString(cmdArgs), exitCode,
					thread4Info.logBuilder.toString(), thread4Error.logBuilder.toString());
			sendAdminResponse(AdminResultCode.SUCCESS, message, session);
		}
	}

	private static class StreamGobblerThread extends Thread {

		private final InputStream is;
		private final String streamEncoding;
		private final StringBuilder logBuilder;

		private StreamGobblerThread(String threadName, InputStream is, String streamEncoding) {
			super(threadName);
			this.setDaemon(true);
			this.is = is;
			this.streamEncoding = streamEncoding;
			this.logBuilder = new StringBuilder(1024 * 1024);
		}

		public void run() {
			BufferedReader br = null;
			try {
				br = new BufferedReader(new InputStreamReader(is, streamEncoding));
				String line = null;
				while ((line = br.readLine()) != null) {
					logBuilder.append(line).append('\n');
				}
			} catch (Throwable t) {
				MainLogger.defaultLog.error("<StreamGobblerThread> gobble stream error.", t);
			} finally {
				if (br != null) {
					try {
						br.close();
					} catch (IOException ignoreEx) {
					}
				}
			}
		}

	}

}
