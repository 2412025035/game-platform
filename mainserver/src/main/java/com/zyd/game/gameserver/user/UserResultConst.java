package com.zyd.game.gameserver.user;

import com.zyd.game.gameserver.constant.ConstComment;
import com.zyd.game.gameserver.constant.ResultConst;

/**
 * 登录 / 实名 / 会话结果码（编号区间 {@code [2020, 3000)}）。
 *
 * <p><b>定位</b>：{@link ResultConst} 的子类，供登录链路使用；继承来的 {@code SUCCESS} /
 * {@code PARAM_ERROR} 等仍解析到基类常量，不是新码。
 *
 * <p><b>2026-12-07 重排</b>：原先 2004 / 2014 是空洞、2061 孤悬在段外；现在连续为
 * {@code 2020–2037}。起点用 2020 而不是 2001，是为了整段避开旧编号（2001–2019 / 2061
 * 已有含义），保证任何一个 id 都不跨版本表示两种意思。<b>id 变化属于协议变更</b>，
 * 客户端必须同步（清单见 {@code game-platform/mainserver/docs/result-codes.md}）。
 *
 * <p><b>并发</b>：常量不可变，类初始化后只读；重复 id 由基类的 {@code CACHE} 当场拒绝。
 */
public class UserResultConst extends ResultConst {
	
	// 编号区间 [2020, 3000)；2026-12-07 重排为连续 2020–2037。
	// 起点用 2020 而不是 2001：旧编号 2001–2019 / 2061 已有含义，整段避开才能保证
	// 任何一个 id 都不跨版本表示两种意思。id 变化属于协议变更：客户端必须同步
	// （见 game-platform/mainserver/docs/result-codes.md）。
	@ConstComment("该服务器已爆满,请选择其他服务器")
	public static final UserResultConst ZONE_IS_FULL = new UserResultConst(2020);
	@ConstComment("未到开服时间")
	public static final UserResultConst ZONE_UNOPEN = new UserResultConst(2021);
	@ConstComment("服务器正在关闭")
	public static final UserResultConst ZONE_IS_CLOSING = new UserResultConst(2022);
	@ConstComment("用户正在登出中，请稍后重试")
	public static final UserResultConst USER_IN_THE_LOGOUT = new UserResultConst(2023);
	@ConstComment("被抢先登录，请重试")
	public static final UserResultConst LOGIN_BE_PREEMPTED = new UserResultConst(2024);
	@ConstComment("登录超时，请重试")
	public static final UserResultConst LOGIN_OUT_DATE = new UserResultConst(2025);
	@ConstComment("用户被冻结")
	public static final UserResultConst USER_FREEZE = new UserResultConst(2026);
	@ConstComment("会话有误")
	public static final UserResultConst SESSION_WRONG = new UserResultConst(2027);
	@ConstComment("用户不存在")
	public static final UserResultConst USER_NOT_EXISTS = new UserResultConst(2028);
	@ConstComment("姓名格式错误")
	public static final UserResultConst NAME_NOT_FORMAT = new UserResultConst(2029);
	@ConstComment("身份证号码格式错误")
	public static final UserResultConst ID_CARD_NOT_FORMAT = new UserResultConst(2030);
	@ConstComment("用户已认证身份")
	public static final UserResultConst HAD_AUTH_ID_CARD = new UserResultConst(2031);
	@ConstComment("身份证不存在")
	public static final UserResultConst ID_CARD_NOT_EXISTS = new UserResultConst(2032);
	@ConstComment("第三方服务请求失败")
	public static final UserResultConst THIRD_SERVICE_POST_FAIL = new UserResultConst(2033);
	@ConstComment("姓名或身份证错误")
	public static final UserResultConst NAME_OR_ID_CARD_ERROR = new UserResultConst(2034);
	@ConstComment("客户端版本错误")
	public static final UserResultConst CLIENT_VERSION_IS_WRONG = new UserResultConst(2035);
	@ConstComment("服务器维护中，不支持登录")
	public static final UserResultConst CAN_NOT_LOGIN = new UserResultConst(2036);
	@ConstComment("用户会话已离线")
	public static final UserResultConst USER_SESSION_ALREADY_REMOVE = new UserResultConst(2037);
	protected UserResultConst(int id) {
		super(id);
	}

}
