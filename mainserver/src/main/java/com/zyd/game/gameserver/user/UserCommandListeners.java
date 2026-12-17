package com.zyd.game.gameserver.user;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.message.cmd.CmdUtil;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.gameserver.user.login.UserLoginParam4Normal;
import com.zyd.game.gameserver.user.login.UserLoginParam4Test;
import com.zyd.game.risk.CommandClass;
import com.zyd.game.risk.CommandType;

/**
 * <b>user 模块的命令监听器</b>：{@code 0_0}/{@code 0_1}/{@code 0_2}/{@code 0_3} 四条命令。
 *
 * <p><b>为什么单独成类</b>：这些方法要用 {@code UserHandler} / {@code UserResponses} /
 * {@code UserLoginParam4*} 等<b>包内</b>类型；{@code UserExtension} 负责引擎生命周期与注册，
 * 监听器本身不继承 {@code Extension}。引擎的
 * {@code ExtensionManager#addListeners(Object)} 是 public 的，所以监听器可以由扩展在启动期注册。
 *
 * <p><b>为什么登录方法最后一个参数写 {@link Session} 而不是 {@code SessionIdentifier}</b>：
 * {@code CmdPbRequestListener} 用「最后参数类型」决定要不要校验「会话已验证」——
 * 写 {@code Session} = 不校验（登录请求本来就到在未验证会话上）；写别的 = 校验。
 * 反过来，业务命令（{@code 0_2}/{@code 0_3}）本该写 {@code SessionIdentifier}，
 * 但分发器对它的取值是 {@code recipient.getPropValue(SessionIdentifier.class)} —— 没人往会话里放过
 * 这个属性，于是业务方法收到 {@code null}（2026-10-30 实测，坑清单第
 * 69 条）。
 * 所以两条都写 {@code Session}：登录靠「不校验」这个语义，业务命令在方法内自己判
 * {@code isValidated()}。分发器修好之后，业务命令可以改回 {@code SessionIdentifier}。
 *
 * <p><b>并发</b>：监听方法在会话 lane（虚拟线程）上按会话串行执行，同一会话不会并发进入。
 */
@CommandClass(CommandType.SESSION)
public final class UserCommandListeners {

    private final ServerContext server;

    /**
     * @param server 引擎上下文（回包要用它；监听器本身不是 {@code Extension}，没有继承来的
     *               {@code sendCmdPbResponse}）
     */
    public UserCommandListeners(ServerContext server) {
        this.server = server;
    }

    /** 正式登录（{@code 0_1}）：参数名与既有客户端一致，业务方法体不变。 */
    @ListenCmdPbRequest(UserResponses.CMD_LOGIN)
    public void handleLogin(String cmd, Message requestMsg, Session session) {
        String sessionId = requestMsg.getString("sessionId");
        int zoneId = requestMsg.getInt("zoneId");
        boolean reconnect = requestMsg.getBool("reconnect");
        String clientVersion = requestMsg.getString("clientVersion");
        String deviceInfo = requestMsg.getString("deviceInfo");
        String os = requestMsg.getString("os");
        UserHandler.instance.handleNormalLogin(session,
                new UserLoginParam4Normal(sessionId, zoneId, reconnect, clientVersion, deviceInfo, os));
    }

    /** 测试登录（{@code 0_0}，后门）：{@code ENABLE_BACK_DOOR} 关着时按「非法命令」回包并关会话。 */
    @ListenCmdPbRequest(UserResponses.CMD_LOGIN_TEST)
    public void handleLoginTest(String cmd, Message requestMsg, Session session) {
        String account = requestMsg.getString("account");
        int zoneId = requestMsg.getInt("zoneId");
        if (!UserConst.ENABLE_BACK_DOOR) {
            EngineLogger.defaultLog.warn("<UserCommandListeners> 非法 loginTest 命令，回包后关闭会话。cmd={} session={} account={} zoneId={}",
                    UserResponses.CMD_LOGIN_TEST, session, account, zoneId);
            UserResponses.sendLoginFailResponse(UserResultConst.ILLEGAL_CMD, UserConst.LOGIN_PROMPT_ILLEGAL_CMD,
                    session, true);
            UserHandler.sessionCloser().closeSessionAsyn(session, UserConst.SESSION_CLOSE_REASON_ILLEGAL_CMD,
                    UserConst.KICK_OUT_DELAY_MS);
            return;
        }
        boolean reconnect = false;
        String clientVersion = requestMsg.hasValue("clientVersion") ? requestMsg.getString("clientVersion")
                : "test_unknown";
        String deviceInfo = "test_unknown";
        String os = "test_unknown";
        UserHandler.instance.handleNormalLogin(session,
                new UserLoginParam4Test(account, zoneId, reconnect, clientVersion, deviceInfo, os));
    }

    /** 身份认证（{@code 0_2}）：业务只回结果，字段由这里写。 */
    @ListenCmdPbRequest(UserResponses.CMD_ID_CARD_AUTH)
    public void idCardAuth(String cmd, Message requestMsg, Session session) {
        User user = requireLogin(cmd, session);
        if (user == null) {
            return;
        }
        String name = requestMsg.getString("name").trim();
        String idCard = requestMsg.getString("idCard").trim();
        UserHandler.IdCardAuthResult result = UserHandler.instance.handleIdCardAuth(user, name, idCard);
        Message responseMsg = Message.create();
        responseMsg.putInt("resultConst", result.resultConst.getId());
        if (result.isAdult != null) {
            responseMsg.putBool("isAdult", result.isAdult.booleanValue());
        }
        CmdUtil.sendCmdPbResponse(server, cmd, responseMsg, session);
    }

    /** 用户行为（{@code 0_3}）：原样把 {@code typeId} 回给客户端（客户端靠它配对）。 */
    @CommandClass(CommandType.GAMEPLAY)
    @ListenCmdPbRequest(UserResponses.CMD_USER_BEHAVIOR)
    public void handlerUserBehavior(String cmd, Message requestMsg, Session session) {
        User user = requireLogin(cmd, session);
        if (user == null) {
            return;
        }
        int typeId = requestMsg.getInt("typeId");
        Message responseMsg = Message.create();
        responseMsg.putInt("resultConst", UserHandler.instance.handlerUserBehavior(user, typeId).getId());
        responseMsg.putInt("typeId", typeId);
        CmdUtil.sendCmdPbResponse(server, cmd, responseMsg, session);
    }

    /**
     * 取「这条会话登录的用户」；取不到就记 WARN 并返回 {@code null}（调用方直接 return）。
     *
     * <p>为什么不抛异常：会话在「登录刚成功但属性还没绑上」的极短窗口里收到业务命令是可能的
     * （客户端连发），把它当异常会让一条正常竞争变成 ERROR 噪音；而这里丢掉一条命令的后果
     * 与客户端重发等价。真正的异常（业务内部失败）仍然照常抛。
     */
    private static User requireLogin(String cmd, Session session) {
        if (!session.isValidated()) {
            EngineLogger.defaultLog.warn("<UserCommandListeners> 会话未验证，忽略命令。cmd={} session={}", cmd,
                    session);
            return null;
        }
        User user = session.getPropValue(User.class);
        if (user == null) {
            EngineLogger.defaultLog.warn("<UserCommandListeners> 会话上没有 User，忽略命令。cmd={} session={}", cmd,
                    session);
        }
        return user;
    }
}
