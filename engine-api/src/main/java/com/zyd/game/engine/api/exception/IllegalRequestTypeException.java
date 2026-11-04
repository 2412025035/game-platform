package com.zyd.game.engine.api.exception;

/**
 * 上行消息类型不合法。我单列它：类型字节不认识通常意味着两端协议版本不一致。
 */
public class IllegalRequestTypeException extends RuntimeException {

	private static final long serialVersionUID = 5357932832239513743L;

	public IllegalRequestTypeException(String message) {
		super(message);
	}

}