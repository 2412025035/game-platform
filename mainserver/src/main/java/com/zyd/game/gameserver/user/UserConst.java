package com.zyd.game.gameserver.user;

import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.gameserver.config.AppConfig;

public class UserConst {
	
	/** 用户状态有效时长，单位秒 */
	public static final int USER_STATE_EXPIRED_SECONDS = 24 * 3600;
	
	/** 登陆失败 */
	public static final String SESSION_CLOSE_REASON_LOGIN_FAIL = "login_fail";
	/** 登陆异常 */
	public static final String SESSION_CLOSE_REASON_LOGIN_ERROR = "login_error";
	/** 在其他地方登陆 */
	public static final String SESSION_CLOSE_REASON_REPEATED_LOGIN_ATTEMPT = "repeated_login_attempt";
	/** 管理员踢出 */
	public static final String SESSION_CLOSE_REASON_ADMIN_KICK_OUT = "admin_kick_out";
	/** 关服 */
	public static final String SESSION_CLOSE_REASON_ZONE_CLOSE = "zone_close";
	/** 非法命令 */
	public static final String SESSION_CLOSE_REASON_ILLEGAL_CMD = "illegal_cmd";
	/**
	 * 配置更新后要求玩家重新登录。
	 *
	 * <p><b>为什么单独一个取值，而不是复用 {@code admin_kick_out}</b>：两者在监控与客诉里
	 * 要分开读 —— 「被管理员踢」通常意味着违规处理，「配置更新踢」是计划内的运维动作。
	 * 折成同一个值之后，一次配置发布会把「踢人告警」刷满，而真正的人工踢人淹没在里面。
	 */
	public static final String SESSION_CLOSE_REASON_CONFIG_UPDATED = "config_updated";
	
	/** 断线提示-您被系统强制下线！ */
	public static final String KICK_OUT_PROMPT_ADMIN_KICK_OUT = "您被系统强制下线！";
	/** 断线提示-您的账号已在其他地方登录！ */
	public static final String KICK_OUT_PROMPT_REPEATED_LOGIN_ATTEMPT = "该账号已在别处登陆，您已被迫下线。";
	/** 断线提示-您所在的服务器即将关闭！ */
	public static final String KICK_OUT_PROMPT_ZONE_CLOSE = "您所在的服务器即将关闭！";
	/**
	 * 断线提示-配置已更新，请重新登录。
	 *
	 * <p>文案要能让玩家知道「重新登录就好」，而不是「服务器坏了」：客户端收到这条提示后
	 * 断开连接，重新登录时会带上自己缓存的配置版本，服务端据此决定要不要下发新内容。
	 */
	public static final String KICK_OUT_PROMPT_CONFIG_UPDATED = "游戏配置已更新，请重新登录获取最新内容。";
	/** 断线延迟时间，单位毫秒 */
	public static final int KICK_OUT_DELAY_MS = 100;
	
	/** 登陆时session的过期时间，单位毫秒 */
	public static final long WEB_SESSION_OUTTIME = 24 * 60 * 60 * 1000L;
	/** 允许的偏差时间，单位毫秒 */
	public static final long RONG_XU_PIAN_CHA = 2 * 60 * 1000L;
	
	/** 防沉迷：当用户连续离线时间超过5小时再上线，累计在线时间会清零 */
	public static final long LOGOUT_TIME_TO_CLEAR_ADDCITION_MS = 5 * 3600 * 1000L;
	/** 防沉迷：当游戏时间3~5小时，用户获得收益（仅经验值）将为正常的50%。 */
	public static final int ADDICTION_HALF_INCOME_START_TIME_S = 3 * 3600;
	/** 防沉迷：当游戏时间超过5小时，用户将无法获得任何收益。 */
	public static final int ADDICTION_ZERO_INCOME_START_TIME_S = 5 * 3600;


	// 登陆提示
	/** 参数有误 */
	public static final String LOGIN_PROMPT_PARAM_ERROR = "login_param_error";
	/** 登陆异常 */
	public static final String LOGIN_PROMPT_EXCEPTION = "login_exception";
	/** 没有该服务器 */
	public static final String LOGIN_PROMPT_ZONE_NOT_EXIST = "server_not_exist";
	/** 服务器已满 */
	public static final String LOGIN_PROMPT_ZONE_IS_FULL = "该服务器已爆满，请选择其他服务器。";
	/** 未到开服时间 */
	public static final String LOGIN_PROMPT_ZONE_UNOPEN = "server_unopen";
	/** 服务器关闭中 */
	public static final String LOGIN_PROMPT_ZONE_IS_CLOSING = "server_closing";
	/** 重复尝试登录 */
	public static final String LOGIN_PROMPT_REPEATED_LOGIN_ATTEMPT = "repeated_login_attempt";
	/** 用户正在登出中，请稍后重试 */
	public static final String LOGIN_PROMPT_USER_IN_THE_LOGOUT = "user_exiting";
	/** 被抢先登录，请重试 */
	public static final String LOGIN_PROMPT_BE_PREEMPTED = "login_be_preempted";
	/** 非法命令 */
	public static final String LOGIN_PROMPT_ILLEGAL_CMD = "illegal_cmd";
	/** 登录参数有误 */
	public static final String LOGIN_PROMPT_LOGIN_PARAM_WRONG = "login_param_wrong";
	/** 会话有误 */
	public static final String LOGIN_PROMPT_SESSION_WRONG = "session_wrong";
	/** 验证过期，请重新登陆 */
	public static final String LOGIN_PROMPT_SESSION_OUTDATE = "session_outdate";
	/** 没有该用户 */
	public static final String LOGIN_PROMPT_USER_NOT_EXISTS = "user_not_exists";
	/** 账号已被冻结，如有疑问请联系客服 */
	public static final String LOGIN_PROMPT_FREEZE = "您的账号因进行了大量的违规操作，已被封禁，若有疑问可联系客服进行申诉！";
	/** 由于您存在违规操作，账号已被封停，如有疑问请联系客服 */
	public static final String LOGIN_PROMPT_CHEAT = "由于您存在违规操作，账号已被封停，如有疑问请联系客服";

	public static final boolean ENABLE_BACK_DOOR = getBooleanValue("EnableBackdoor", false);

	private static boolean getBooleanValue(String key, boolean defaultValue) {
		return AppConfig.getBoolean(key, defaultValue);
	}


	public static String buildSessionIdentifierDesc(SessionIdentifier sessionIdentifier) {
		StringBuilder builder = new StringBuilder();
		builder.append(sessionIdentifier.getClass().getSimpleName());
		builder.append("[sessionIdKey=");
		builder.append(sessionIdentifier.getSessionIdKey());
		builder.append(", registerTimeMS=");
		builder.append(sessionIdentifier.getRegisterTimeNS());
		builder.append(", ip=");
		builder.append(sessionIdentifier.getIP());
		builder.append("]");
		return builder.toString();
	}
}
