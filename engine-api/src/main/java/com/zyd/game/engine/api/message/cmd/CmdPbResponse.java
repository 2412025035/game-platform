package com.zyd.game.engine.api.message.cmd;

import com.zyd.game.protobuf.support.Message;

/**
 * Protobuf 扩展响应消息基类。我把"命令字 + 消息体"这一对收进一个抽象方法，好让子类只关心内容。
 *
 * @see CmdResponse
 * @see CmdUtil
 */
public abstract class CmdPbResponse extends CmdResponse {

	/** 设置响应内容。我要求 cmd 与消息体一起设：分两次设容易出现"cmd 换了、载荷还是旧的"。 */
	public abstract void setContent(String cmd, Message msg);

}