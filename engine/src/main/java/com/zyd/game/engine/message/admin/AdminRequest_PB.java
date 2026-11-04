package com.zyd.game.engine.message.admin;
import com.zyd.game.engine.api.message.admin.AdminRequest;

import com.zyd.game.engine.api.buffer.MyByteBuffer;

import java.util.Arrays;

public class AdminRequest_PB extends AdminRequest {

	private final String user;
	private final String password;
	private final String cmd;
	private final String[] cmdArgs;
	private boolean isSuperAdministrator;

	AdminRequest_PB(MyByteBuffer input) {
		super(input);
		user = input.getPrefixedString(1);
		password = input.getPrefixedString(1);
		cmd = input.getPrefixedString(2);
		int cmdArgsLength = input.getInt();
		cmdArgs = new String[cmdArgsLength];
		for (int i = 0; i < cmdArgs.length; i++) {
			cmdArgs[i] = input.getPrefixedString(4);
		}
	}

	@Override
	public String getUser() {
		return user;
	}

	@Override
	public String getPassword() {
		return password;
	}

	@Override
	public String getCmd() {
		return cmd;
	}

	@Override
	public String[] getCmdArgs() {
		return cmdArgs;
	}

	public void setSuperAdministrator(boolean isSuperAdministrator) {
		this.isSuperAdministrator = isSuperAdministrator;
	}

	public boolean isSuperAdministrator() {
		return isSuperAdministrator;
	}

	@Override
	public String toString() {
		StringBuilder builder = new StringBuilder();
		builder.append("AdminRequestFromProto[user=");
		builder.append(user);
		builder.append(", password=");
		builder.append(password);
		builder.append(", cmd=");
		builder.append(cmd);
		builder.append(", cmdArgs=");
		builder.append(Arrays.toString(cmdArgs));
		builder.append("]");
		return builder.toString();
	}

}
