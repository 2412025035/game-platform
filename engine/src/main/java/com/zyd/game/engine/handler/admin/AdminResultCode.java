package com.zyd.game.engine.handler.admin;

/**
 * 管理员命令执行结果码常量。
 */
public class AdminResultCode {
	public static final int SUCCESS = 1;
	public static final int UNACCESSIBLE_IP = 11;// 不被允许的IP
	public static final int USER_NOT_EXIST = 12;// 用户不存在
	public static final int WRONG_PASSWORD = 13;// 密码不正确
	public static final int UNKNOWN_CMD = 14;// 未知命令
	public static final int UNSUPPORTED = 15;// 不支持
	public static final int WRONG_ARGUMENTS = 16;// 参数有误
	public static final int EXECUTE_FAIL = 17;// 执行失败
	public static final int EXECUTE_ERROR = 18;// 执行错误
	public static final int EXCEPTION = 19;// 异常
	
}