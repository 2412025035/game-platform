package com.zyd.game.gameserver.user;

import com.zyd.game.gameserver.config.ConfigCaches;
import com.zyd.game.gameserver.config.MSWorkspaceConfigInitial;
import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.user.idcard.IdCardUtil;
import com.zyd.game.gameserver.user.record.UserLoginRecord;
import com.zyd.game.gameserver.util.MessageUtil;
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.misc.consts.CommonConfigKeys;
import com.zyd.game.protobuf.support.Message;

/**
 * user 模块<b>回包与通知</b>的唯一构造处：登录成功/失败、两类踢人通知。
 *
 * <p><b>为什么从扩展类里搬出来</b>：这些方法的调用方是<b>业务</b>
 * （{@code AbstractLoginRegistrar} 的登录编排、{@code UserHandler} 的踢人、
 * {@code UserAddictionKickOutType} 的防沉迷踢人），而扩展类是<b>引擎那一侧</b>的绑定。
 * 业务静态调用「某个引擎的扩展类」有两个后果：① 换引擎时业务要跟着改；
 * ② 删掉旧扩展时，业务侧会跟着编译不过。所以把「拼消息 + 走端口发送」独立出来，
 * 扩展只负责<b>把请求交给业务</b>，回包一律从这里出去。
 *
 * <p><b>消息类型就是线上契约</b>：这里用 {@code protobuf-support} 的 {@code Message}
 * （字段名 → 值），由 {@code compat/PbResponseSender} 交给引擎组帧。
 * 字段名一旦写错，客户端对应字段会恒为 0 而服务端日志一切正常 —— 所以字段名改动必须与客户端同步。
 *
 * <p><b>并发</b>：无状态；{@code MessageUtil.create()} 每次新建消息对象，不共享。
 */
final public class UserResponses {

    /** 测试登录（后门，见 {@code UserConst.ENABLE_BACK_DOOR}）。 */
    static final String CMD_LOGIN_TEST = "0_0";

    /** 正式登录。 */
    static final String CMD_LOGIN = "0_1";

    /** 身份认证。 */
    static final String CMD_ID_CARD_AUTH = "0_2";

    /** 用户行为。 */
    static final String CMD_USER_BEHAVIOR = "0_3";

    /** 通知被踢下线。 */
    static final String NOTIFY_KICK_OUT = "0_A";

    /** 通知防沉迷被踢下线。 */
    static final String NOTIFY_KICK_OUT_4_ADDICTION = "0_B";

    private UserResponses() {
    }

    /**
     * 登录失败回包。
     *
     * @param resultConst 失败原因。参数类型是 userjob 那套 {@code ResultConst}（本模块的
     *                    {@code ResultConst} 继承它），因为调用方既有 {@code AbstractLoginRegistrar}
     *                    （userjob 口径）也有 {@code UserHandler}（本模块口径）—— 取父类型才能两边都收
     * @param session     目标会话（engine-api 口径；自有引擎的会话与外部会话都能进，见
     *                    {@code PbResponseSender} 的两个实现）
     * @param test        {@code true} 回 {@code 0_0}（测试登录），否则 {@code 0_1}
     */
    public static void sendLoginFailResponse(com.zyd.game.gameserver.constant.ResultConst resultConst, String failMsg,
                                      com.zyd.game.engine.api.session.SessionIdentifier session, boolean test) {
        Message responseMsg = MessageUtil.create();
        responseMsg.putInt("resultConst", resultConst.getId());
        responseMsg.putString("resultMsg", failMsg);
        String cmd = test ? CMD_LOGIN_TEST : CMD_LOGIN;
        UserHandler.pbResponseSender().send(cmd, responseMsg, session);
    }

    /**
     * 登录成功回包。
     *
     * <p>字段清单与客户端契约一一对应，顺序即历史顺序 —— <b>不要重排</b>：改顺序本身不改字节，
     * 但会让「与旧版本逐字段对比」这件事失去参照。
     */
    public static void sendLoginOKResponse(User user, com.zyd.game.engine.api.session.SessionIdentifier session, Zone zone,
                                    UserData userData, long rqstMsgSeed, long latestLoginTimeMS,
                                    long latestLogoutTimeMS, boolean test) {
        Message responseMsg = MessageUtil.create();
        responseMsg.putInt("resultConst", ResultConst.SUCCESS.getId());
        responseMsg.putString("resultMsg", "success");
        responseMsg.putLong("userId", user.getId());
        responseMsg.putLong("timestamp", (System.currentTimeMillis() / 1000L));
        responseMsg.putLong("zoneOpenTime", (zone.getZoneResource().getMinOpenDateTime().getTime() / 1000L));
        responseMsg.putLong("registerTime", userData.getRegisterTime().getTime() / 1000L);
        responseMsg.putLong("rqstMsgSeed", rqstMsgSeed);
        responseMsg.putInt("addictionSeconds", userData.getAddictionSeconds());
        responseMsg.putBool("isAdult", userData.isAdult());
        responseMsg.putLong("latestLoginTime", latestLoginTimeMS / 1000L);
        responseMsg.putLong("latestLogoutTime", latestLogoutTimeMS / 1000L);
        responseMsg.putLong("timeOffsetGMT", MSWorkspaceConfigInitial.instance.getTimeMillisOffsetGMT() / 1000L);
        responseMsg.putInt("zoneId", zone.getZoneId());
        responseMsg.putString("zoneName", zone.getZoneName());
        responseMsg.putBool("isAssistAccount", userData.isAssistAccount());
        responseMsg.putBool("hadAuthIdCard", IdCardUtil.isIdCardRight(userData.getIdCard()));
        String gameId = ConfigCaches.common().getValueAsString(CommonConfigKeys.GAME_ID.getKey());
        responseMsg.putString("gameId", gameId);
        responseMsg.putLong("accountId", userData.getAccountId());
        responseMsg.putInt("consecutiveLoginDays", UserLoginRecord.getUserLoginRecord(user).getConsecutiveLoginDays());
        String cmd = test ? CMD_LOGIN_TEST : CMD_LOGIN;
        UserHandler.pbResponseSender().send(cmd, responseMsg, session);
    }

    /**
     * 顶号通知。
     *
     * <p>调用方紧接着会延迟关会话（{@code KICK_OUT_DELAY_MS}），所以这条必须先发出去 ——
     * 先关再发的话客户端只看到连接断了、不知道原因。
     */
    static void sendKickOutNotify(String reason, com.zyd.game.engine.api.session.SessionIdentifier session) {
        Message notifyMsg = MessageUtil.create();
        notifyMsg.putString("reason", reason);
        UserHandler.pbResponseSender().send(NOTIFY_KICK_OUT, notifyMsg, session);
    }

    /** 防沉迷踢人通知。 */
    public static void sendKickOut4AddictionNotify(int reason, com.zyd.game.engine.api.session.SessionIdentifier session) {
        Message notifyMsg = MessageUtil.create();
        notifyMsg.putInt("reason", reason);
        UserHandler.pbResponseSender().send(NOTIFY_KICK_OUT_4_ADDICTION, notifyMsg, session);
    }
}
