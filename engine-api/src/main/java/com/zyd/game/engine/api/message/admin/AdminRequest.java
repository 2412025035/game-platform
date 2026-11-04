package com.zyd.game.engine.api.message.admin;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.api.message.Request;

/**
 * 管理员请求消息抽象基类。我把构造器放宽到 {@code protected}，是因为实现搬到了另一个模块。
 * <p>
 * <b>为什么构造器是 {@code protected} 而不是包内可见</b>：具体实现
 * {@code AdminRequest_PB} 在 engine 运行时模块（不同包、不同模块），
 * 包内可见的构造器它访问不到。这里放宽到 {@code protected} 是拆模块的必然结果，
 * 不是随手放宽可见性。
 */
public abstract class AdminRequest extends Request {

	protected AdminRequest(MyByteBuffer myByteBuffer) {
	}

	public abstract String getUser();

	public abstract String getPassword();

	public abstract String getCmd();

	public abstract String[] getCmdArgs();

	public abstract void setSuperAdministrator(boolean isSuperAdministrator);

	public abstract boolean isSuperAdministrator();

	@Override
	public final byte getMessageType() {
		return MessageTypes.ADMIN;
	}

	public abstract String toString();

}