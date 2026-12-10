package com.zyd.game.gameserver.admin;

import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.gameserver.log.MainLogger;
import org.apache.commons.cli.*;

import java.io.PrintWriter;
import java.io.Writer;

abstract class AdminHandler_CommandLine extends AdminHandler {

	private static final String OPTION_HELP = "help";
	private final Options options = new Options();

	public AdminHandler_CommandLine(String description) {
		super(description);
		this.options.addOption(Option.builder(OPTION_HELP).desc("帮助").build());
	}

	@Override
	protected void init() {
		super.init();
		this.buildOptions(this.options);
	}

	@Override
	protected void destroy() {
		super.destroy();
	}

	protected void buildOptions(Options options) {
	}

	@Override
	final public void handleEvent(AdminRequestEvent event) throws Throwable {
		CommandLine commandLine = new DefaultParser().parse(this.options, event.cmdArgs, true);
		if (commandLine.hasOption(OPTION_HELP)) {
			String helpInfo = getHelpInfo(event);
			this.sendAdminResponse(AdminResultCode.SUCCESS, helpInfo, event.session);
			return;
		}
		try {
			this._handleEvent(event, commandLine);
		} catch (Throwable t) {
			MainLogger.defaultLog.error("<AdminHandler_CommandLine> execute admin request event error. adminUser={} cmd={} cmdArgs={}", event.user, event.cmd, event.cmdArgs, t);
			String helpInfo = getHelpInfo(event);
			this.sendAdminResponse(AdminResultCode.EXCEPTION, String.format("Exception(%s)\nHelpInfo:\n%s", t.getMessage(), helpInfo), event.session);
		}
	}

	abstract protected void _handleEvent(AdminRequestEvent event, CommandLine commandLine) throws Throwable;

	private String getHelpInfo(AdminRequestEvent event) {
		StringBuilder sb = new StringBuilder(126);
		HelpFormatter helpFormatter = new HelpFormatter();
		PrintWriter pw = new PrintWriter(new MyWriter(sb), true);
		helpFormatter.printHelp(pw, 80, event.cmd, "arguments:", options, 2, 4, "that's all!");
		pw.flush();
		pw.close();
		return sb.toString();
	}

	private static class MyWriter extends Writer {
		private final StringBuilder sb;

		public MyWriter(StringBuilder sb) {
			this.sb = sb;
		}

		@Override
		public void write(char[] buffer, int offset, int length) {
			for (int i = 0; i < length; i++) {
				char ch = buffer[offset + i];
				sb.append(ch);
			}
		}

		@Override
		public void flush() {
		}

		@Override
		public void close() {
		}

	}
}
