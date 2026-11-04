package com.zyd.game.engine.api.exception;

/**
 * 会话编号不合法。我让它继承 IllegalArgumentException：调用方传错参数时它本就该是参数错误。
 */
public class IllegalSessionIdException extends IllegalArgumentException {

	private static final long serialVersionUID = -1103410127804226619L;
	
	public IllegalSessionIdException(String message) {
		super(message);
	}

}