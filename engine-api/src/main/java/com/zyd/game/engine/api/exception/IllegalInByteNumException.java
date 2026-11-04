package com.zyd.game.engine.api.exception;

/**
 * 上行消息的字节个数不合法。我单列这个异常，是为了让"帧头声明的长度与实际字节不符"能被单独统计。
 */
public class IllegalInByteNumException extends RuntimeException {

	private static final long serialVersionUID = -8762165533454460787L;
	
	public IllegalInByteNumException(String message) {
		super(message);
	}

}