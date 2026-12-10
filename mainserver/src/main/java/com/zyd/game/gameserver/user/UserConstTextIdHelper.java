package com.zyd.game.gameserver.user;

import static com.zyd.game.gameserver.user.TextIdRegister.Language;


/** 登录提示文案的 id 与中文映射（由 {@link TextIdRegister} 反射登记）。 */
public class UserConstTextIdHelper {
    //[102001000,102001999)

    /** 没有该用户 */
    @Language(text = "没有该用户")
    public static final int LOGIN_PROMPT_USER_NOT_EXISTS = 102001000;
    /** 被抢先登录，请重试 */
    @Language(text = "被抢先登录，请重试")
    public static final int TEXT_UID_LOGIN_PROMPT_BE_PREEMPTED = 102001001;
    /** 没有该服务器 */
    @Language(text = "没有该服务器")
    public static final int LOGIN_PROMPT_ZONE_NOT_EXIST = 102001002;
    /** 服务器已满 */
    @Language(text = "服务器已满")
    public static final int LOGIN_PROMPT_ZONE_IS_FULL = 102001003;
    /** 服务器关闭中 */
    @Language(text = "服务器关闭中")
    public static final int LOGIN_PROMPT_ZONE_IS_CLOSING = 102001004;
    /** 登陆异常 */
    @Language(text = "登陆异常")
    public static final int LOGIN_PROMPT_EXCEPTION = 102001005;
    /** 未到开服时间 */
    @Language(text = "未到开服时间")
    public static final int LOGIN_PROMPT_ZONE_UNOPEN = 102001006;
    /** 登录参数有误 */
    @Language(text = "登录参数有误")
    public static final int LOGIN_PROMPT_LOGIN_PARAM_WRONG = 102001007;
    /** 会话有误 */
    @Language(text = "会话有误")
    public static final int LOGIN_PROMPT_SESSION_WRONG = 102001008;
    /** 验证过期，请重新登陆 */
    @Language(text = "验证过期，请重新登陆")
    public static final int LOGIN_PROMPT_SESSION_OUTDATE = 102001009;
    /** 断线提示-您的账号已在其他地方登录！ */
    @Language(text = "断线提示-您的账号已在其他地方登录！")
    public static final int KICK_OUT_PROMPT_REPEATED_LOGIN_ATTEMPT = 102001010;
    /** 断线提示-您被冻结了！ */
    @Language(text = "断线提示-您被冻结了！")
    public static final int KICK_OUT_USER_FREEZE = 102001011;

    @Language(text = "客户端版本错误")
    public static final int CLIENT_VERSION_IS_WRONG = 102001012;

    /** 服务器关闭中 */
    @Language(text = "服务器维护中，不支持登录")
    public static final int CAN_NOT_LOGIN = 102001013;
    static void init() {
        TextIdRegister.register(UserConstTextIdHelper.class);
    }

    static void destroy() {
    }

    public static String translateToText(int id) {
        return TextIdRegister.translateToText(id);
    }
}
