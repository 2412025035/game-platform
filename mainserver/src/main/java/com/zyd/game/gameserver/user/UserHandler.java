package com.zyd.game.gameserver.user;

import com.zyd.game.base.util.Dates;
import com.zyd.game.gameserver.compat.PbResponseSender;
import com.zyd.game.gameserver.compat.SessionCloser;
import com.zyd.game.gameserver.config.ConfigCaches;
import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.event.EventBus;
import com.zyd.game.gameserver.event.Subscribe;
import com.zyd.game.gameserver.event.user.UserBehaviorEvent;
import com.zyd.game.gameserver.event.user.UserLoginEvent;
import com.zyd.game.gameserver.event.user.UserLogoutEvent;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.scheduler.SchedulerManager;
import com.zyd.game.gameserver.user.addiction.UserAddictionKickOutScheduler;
import com.zyd.game.gameserver.user.idcard.HttpIdCardValidator;
import com.zyd.game.gameserver.user.idcard.IdCardUtil;
import com.zyd.game.gameserver.user.idcard.IdCardValidator;
import com.zyd.game.gameserver.user.idcard.ValidateResult;
import com.zyd.game.gameserver.user.login.AbstractLoginRegistrar;
import com.zyd.game.gameserver.user.login.LocalRegisterDriver;
import com.zyd.game.gameserver.user.login.LoginRegisterPlan;
import com.zyd.game.gameserver.user.login.LoginSessionHandle;
import com.zyd.game.gameserver.user.login.RealUserLoginRegistrar;
import com.zyd.game.gameserver.user.login.UserLoginParam;
import com.zyd.game.gameserver.user.record.AccountOnlineRecordDAO;
import com.zyd.game.gameserver.user.record.UserLogWriter;
import com.zyd.game.gameserver.user.record.UserLoginRecord;
import com.zyd.game.gameserver.user.record.UserOnlineRecord;
import com.zyd.game.gameserver.user.record.UserOnlineRecordDAO;
import com.zyd.game.misc.consts.AddictionConst;
import com.zyd.game.misc.consts.CommonConfigKeys;

import java.util.Date;
import java.util.Objects;

public class UserHandler {

    public static final UserHandler instance = new UserHandler();

    private final IdCardValidator idCardValidator = HttpIdCardValidator.of(MainLogger.defaultLog,
            () -> ConfigCaches.common().getValueAsString(CommonConfigKeys.ID_CARD_VALIDATOR_URL.getKey()),
            () -> ConfigCaches.common().getValueAsString(CommonConfigKeys.ID_CARD_VALIDATOR_APP_CODE.getKey()),
            AddictionConst.ID_CARD_VALIDATOR_CACHE_SIZE);

    private UserHandler() {
    }

    /**
     * 关闭会话的出口（见 {@code compat/SessionCloser}）。
     *
     * <p>组合根在启动期用 {@link #setSessionCloser} 装成
     * {@code EngineSessionCloser.of(transportManager)}。安装前调用会抛
     * （{@link SessionCloser#NOT_INSTALLED}）—— 启动顺序错了要当场看得见。
     *
     * <p>为什么是字段而不是参数：{@code UserHandler} 是静态单例，调用点散在登录/踢人/事件里；
     * 让每个调用方都多传一个 closer 会把「关会话」扩散到更多签名上，而它只是基础设施。
     *
     * <p>为什么不是「可随时替换的全局单例」：{@link #setSessionCloser} 只在启动期允许一次
     * （已换过再换会抛），避免运行期有人把出口换掉而调用方看不出来。
     */
    private volatile SessionCloser sessionCloser = SessionCloser.NOT_INSTALLED;

    /**
     * 回包/通知的发送出口（见 {@code compat/PbResponseSender}）。
     *
     * <p>组合根在启动期装成 {@code EnginePbResponseSender.of(serverContext)}。它同时承载登录回包
     * （{@code 0_0}/{@code 0_1}）与踢人通知（{@code 0_A}/{@code 0_B}）—— 同一个动作，
     * 不该有第二个端口。
     */
    private volatile PbResponseSender pbResponseSender = PbResponseSender.NOT_INSTALLED;

    /**
     * 由组合根在启动期安装回包出口（只允许一次）。
     *
     * @throws IllegalStateException 已经安装过
     */
    public void setPbResponseSender(PbResponseSender pbResponseSender) {
        Objects.requireNonNull(pbResponseSender, "pbResponseSender");
        if (this.pbResponseSender != PbResponseSender.NOT_INSTALLED) {
            throw new IllegalStateException("<UserHandler> 回包出口已安装过，不允许运行期替换");
        }
        this.pbResponseSender = pbResponseSender;
    }

    /** 回包出口（给 {@code UserExtension} 的静态发送方法用）。 */
    static PbResponseSender pbResponseSender() {
        return instance.pbResponseSender;
    }

    /**
     * 会话关闭出口（给 {@code AbstractLoginRegistrar} 用；迁移期端口）。
     *
     * <p>包内可见而不是 public：它是基础设施，不该出现在业务可见面上。
     */
    public static SessionCloser sessionCloser() {
        return instance.sessionCloser;
    }

    /**
     * 由组合根在启动期安装会话关闭出口（只允许一次）。
     *
     * @throws IllegalStateException 已经安装过（默认实现之外又被换过一次）
     */
    public void setSessionCloser(SessionCloser sessionCloser) {
        Objects.requireNonNull(sessionCloser, "sessionCloser");
        if (this.sessionCloser != SessionCloser.NOT_INSTALLED) {
            throw new IllegalStateException("<UserHandler> 会话关闭出口已安装过，不允许运行期替换");
        }
        this.sessionCloser = sessionCloser;
    }

    public void init() {
        EventBus.COMMON_SYN.register(this);
        // 只注册「跨日结算」这一条（00:00 + 60s）：它写日在线秒数与登录次数。
        // 另一条 {@code UserOnlineRecord.createJobContextForTotalOnlineSecond()}（每 60s 给每个
        // 在线用户广播 {@code UserOnlineSecondChangeEvent}）**不注册**：那个事件在 {@code game-platform/}
        // 内零订阅者（2026-11-11 全仓核对，只有它的定义与那一处 post）。要启用它，先给事件加订阅者，
        // 否则就是每 60 秒给所有在线用户各派一次空转任务。
        SchedulerManager.Schedulor.register(UserOnlineRecord.createJobContext());
        SchedulerManager.Schedulor.register(UserLoginRecord.createJobContext());
    }

    public void destroy() {
        EventBus.COMMON_SYN.unregister(this);
    }

    // ========== 处理登录 ==========

    public void handleNormalLogin(com.zyd.game.engine.api.session.Session session, UserLoginParam userLoginParam) {
        RealUserLoginRegistrar loginRegistrar = new RealUserLoginRegistrar(session, userLoginParam);
        handleLogin(session, loginRegistrar);
    }

    /**
     * 登录注册的执行器（<b>唯一</b>驱动）：非 {@code null} 时 {@link #handleLogin} 把注册投到会话 lane。
     *
     * <p>为什么是「启动期安装一次」而不是系统属性：它决定了「谁负责同一会话的串行化」，
     * 是基础设施选择，不该散落在命令行里；而安装后不允许再换（见 {@link #useLaneLoginDriver}）。
     * {@code null} 只应出现在「组合根还没跑到安装那一步」，此时登录会响亮失败（见 {@code handleLogin}）。
     */
    private volatile com.zyd.game.engine.api.SessionRequestExecutor laneExecutor;

    /**
     * 由自有引擎的组合根在启动期安装 lane 驱动（只允许一次）。
     *
     * <p>安装后 {@link #handleLogin} 会把注册投递到 {@code sessionIdKey} 的车道，
     * 由 {@link LocalRegisterDriver} 执行「校验 → 注册 / 失败回包」。
     *
     * @throws IllegalStateException 已经安装过
     */
    public void useLaneLoginDriver(com.zyd.game.engine.api.SessionRequestExecutor laneExecutor) {
        Objects.requireNonNull(laneExecutor, "laneExecutor");
        if (this.laneExecutor != null) {
            throw new IllegalStateException("<UserHandler> lane 登录驱动已安装过，不允许运行期替换");
        }
        this.laneExecutor = laneExecutor;
    }

    /**
     * 已安装的 lane 执行器；{@code null} = 组合根还没安装。
     *
     * <p><b>为什么给包内用</b>：{@code UserService.runIfOnline*} / {@code UserSerialDispatch}
     * 要在「把任务投到某个用户的 lane」时拿它。lane 未安装时不能直接调 {@code submit}
     * （会 NPE），调用方必须先判空并返回失败码。
     */
    com.zyd.game.engine.api.SessionRequestExecutor laneExecutorOrNull() {
        return laneExecutor;
    }

    /**
     * 登录的唯一汇聚点：<b>只投递到会话 lane</b>。
     *
     * <p><b>2026-11-16 起没有第二条路</b>：外部引擎（userjob）路径已删，原先的 {@code else}
     * 分支调 {@code MyRequestExecutor.getUserJobClient()}。现在 lane 未安装意味着组合根漏了
     * {@link #useLaneLoginDriver}，必须响亮失败并给客户端回包 —— 静默丢请求的表现是
     * 「连上了、没有回包、日志里也没有错误」。
     *
     * <p><b>为什么参数是 {@link AbstractLoginRegistrar}</b>：它是
     * {@link LoginRegisterPlan} 的实现载体（校验 / 失败回调 / 注册主体三项都在它里面）。
     */
    private void handleLogin(com.zyd.game.engine.api.session.Session session,
            AbstractLoginRegistrar loginRegistrar) {
        LoginSessionHandle sessionHandle = LoginSessionHandle.of(session);
        try {
            com.zyd.game.engine.api.SessionRequestExecutor lane = this.laneExecutor;
            if (lane != null) {
                // 自有引擎：投递到会话 lane（同一会话 FIFO，跨会话并行）。
                LocalRegisterDriver.registerOnLane(lane, session.getSessionIdKey(), sessionHandle, loginRegistrar);
            } else {
                // 组合根漏装 lane 驱动：这不是「回落到 userjob」，那条路已删。
                throw new IllegalStateException("<UserHandler> 登录驱动未安装：自有引擎的组合根必须在启动期调 "
                        + "useLaneLoginDriver(...)；外部引擎路径（userjob）已随退出清单删除。session=" + session);
            }
        } catch (Throwable t) {
            MainLogger.defaultLog.error("<UserHandler> handle login error.session={} ", session, t);
            UserResponses.sendLoginFailResponse(UserResultConst.EXCEPTION,
                    loginRegistrar.translateText(UserConstTextIdHelper.LOGIN_PROMPT_EXCEPTION),
                    session, loginRegistrar.isTest());
            sessionCloser.closeSessionAsyn(session, UserConst.SESSION_CLOSE_REASON_LOGIN_ERROR, UserConst.KICK_OUT_DELAY_MS);
        }
    }

    public void doKickOutSession(com.zyd.game.engine.api.session.SessionIdentifier newSession, long userIdMayNotExists, String kickOutPrompt,
                          com.zyd.game.engine.api.session.SessionIdentifier oldSession) {
        // 日志
        MainLogger.defaultLog.debug("<UserHandler> kick out old session then login! oldSession={} newSession={} userId={}",
                oldSession, newSession, userIdMayNotExists);
        // 踢下线
        kickOutSession(oldSession, userIdMayNotExists, UserConst.SESSION_CLOSE_REASON_REPEATED_LOGIN_ATTEMPT,
                kickOutPrompt, true);
    }

    // ========== 事件处理 ==========

    @Subscribe(priority = Byte.MAX_VALUE)
    public void onUserLogin(UserLoginEvent event) {
        User user = event.user;
        // 在线情况
        UserOnlineRecord.getUserOnlineRecord(user).updateOnUserLogin(event.loginTimeMS);
        // 登陆情况
        UserLoginRecord.getUserLoginRecord(user).updateOnUserLogin(event.loginTimeMS);
        // 用户日志记录
        UserLogWriter.logUserLogin(user, event.reconnect, event.clientVersion, event.deviceInfo, event.os);
        // 更新登录次数
        Date loginDate = Dates.toDate(event.loginTimeMS);
        // 业务接入点：军团 id 由玩法层的军团系统提供，迁入基础架构时移除，
        // 这里记 0。接回军团系统时改回真实值，否则 UserOnlineRecord.ArmyId 会一直是 0。
        long armyId = 0L;
        UserOnlineRecordDAO.increaseLoginCount(user.getId(), loginDate, armyId);
        AccountOnlineRecordDAO.increaseLoginCount(UserData.getUserData(user).getAccountId(), user.getId(), loginDate);
        // 业务接入点：登录后的数据采集 / 统计上报（参数是 accountId / userId / packageId / channelId / IP），
        // 随玩法与运营统计一起移除。
        // 接回统计时在这里取，不要挪到 onUserLogout —— 登录事件与登出事件各自只带自己那一刻的数据。
    }

    @Subscribe(priority = Byte.MIN_VALUE + 1)
    public void onUserLogout(UserLogoutEvent event) {
        User user = event.user;
        UserData userData = UserData.removeUserData(user);
        // 先判空再取登录时间：重复注销 / 部分注销时 removeUserData 返回 null，
        // 原写法在这一行就 NPE（T01 修）。durationMs 为 0 表示「这次没有可用的登录时间」，
        // 接回统计时不要把它当成真实在线时长。
        long durationMs = 0L;
        if (userData != null) {
            durationMs = event.logoutTimeMS - userData.getLatestLoginTime().getTime();
            userData.updateOnUserLogout(event.logoutTimeMS);
        }
        UserOnlineRecord userOnlineRecord = UserOnlineRecord.removeUserOnlineRecord(user);
        if (userOnlineRecord != null) {
            // 保存失败必须**就地捕获**：它下面还有「写累计在线秒数」等收尾动作，
            // 让异常穿出去会把整段注销处理打断 —— 实测（2026-10-29，注入写库失败）当天记录与
            // 累计在线秒数会一起丢，而累计值是纯粹的损失（丢一段当天时长还能讨论，丢累计没有道理）。
            // 这里记 ERROR 并带上 userId 与注销原因：事件总线只会打一条「dispatching event error」，
            // 从那条日志看不出是哪个用户、哪个处理器失败的。
            try {
                userOnlineRecord.save();
            } catch (Throwable t) {
                MainLogger.defaultLog.error("<UserHandler> 在线记录保存失败，继续执行注销收尾。userId={} reason={}",
                        user.getIdKey(), event.reason, t);
            }
            userOnlineRecord.updateOnUserLogout(event.logoutTimeMS);
        }
        // 登陆情况!!
        UserLoginRecord.getUserLoginRecord(user).updateOnUserLogin(event.logoutTimeMS);
        UserLogWriter.logUserLogout(user, event.reason);
        // 移除防沉迷管理
        UserAddictionKickOutScheduler.instance.remPreventAddictionUser(user.getId());
        // 业务接入点：登出后的数据采集 / 统计上报（迁移前由三条玩法与运营统计调用组成），
        // 随玩法与运营统计一起移除。
        // 接回统计时用上面的 durationMs，不要重新取时间戳：重新取会把「登出处理耗时」
        // 算进在线时长。注意 0 表示这次没有可用的登录时间（重复/部分注销）。
    }

    @Subscribe(priority = Byte.MIN_VALUE)
    public void onUserLogoutFinally(UserLogoutEvent event) {
        User user = event.user;
        UserPropKey[] userPropKeys = UserPropKey.values();
        for (int i = userPropKeys.length - 1; i >= 0; i--) {
            UserPropKey propKey = userPropKeys[i];
            Object propValue = propKey.autoRemoveWhileLogout ? user.deleteUserProp(propKey) : user.getUserPropMaybeNull(propKey);
            if (propValue != null && propValue instanceof UserLogoutListerner) {
                UserLogoutListerner userLogoutListerner = (UserLogoutListerner) propValue;
                try {
                    userLogoutListerner.onUserLogout(event);
                } catch (Throwable t) {
                    MainLogger.defaultLog.error("<UserHandler> trigger user logout event to user prop error. propKey={} user={}", propKey, user, t);
                }
            }
            if (propKey.autoRemoveWhileLogout && propValue != null && propValue instanceof AutoCloseable) {
                AutoCloseable autoCloseable = (AutoCloseable) propValue;
                try {
                    autoCloseable.close();
                } catch (Throwable t) {
                    MainLogger.defaultLog.error("<UserHandler> auto close user prop error. propKey={} user={}", propKey, user, t);
                }
            }
        }
    }

    // ========== 其他调用 ==========

    /**
     * 踢人（业务入口）。
     *
     * <p><b>为什么参数是 {@code engine-api} 的标识</b>：关会话与发通知两个动作都走端口
     * （{@code SessionCloser} / {@code PbResponseSender}），它们只认引擎口径的标识。
     */
    public void kickOutSession(com.zyd.game.engine.api.session.SessionIdentifier sessionIdentifier, long ownerUId, String closeReason,
                               String kickOutPrompt, boolean notifyUser) {
        MainLogger.defaultLog.debug("<UserHandler> kick out session. sessionIdentifier={} userId={} kickOutPrompt={} closeReason={}", sessionIdentifier,
                ownerUId, kickOutPrompt, closeReason);
        if (notifyUser) {
            // 通知断线
            UserResponses.sendKickOutNotify(kickOutPrompt, sessionIdentifier);
            // 等待100ms，让通知下达后再断开
            sessionCloser.closeSessionAsyn(sessionIdentifier, closeReason, UserConst.KICK_OUT_DELAY_MS);
        } else {
            sessionCloser.closeSessionAsyn(sessionIdentifier, closeReason, 0);
        }
    }

    /**
     * 实名认证的业务判定结果：<b>不</b>接收、也不写消息。
     *
     * <p><b>为什么改成返回结果</b>：原先最后一个参数是外部协议层的 {@code Message}，业务往里写
     * {@code resultConst}。换引擎时自有引擎那边用的是 {@code protobuf-support} 的
     * {@code Message}，两种类型没有继承关系 —— 于是「业务方法收一个 Message」这条路走不通。
     * 而「往消息里写哪个字段」本来就是<b>协议层的事</b>：这里只回结果，各引擎的扩展自己写。
     *
     * <p><b>{@link #isAdult} 为 {@code null}</b> 表示这个字段不该出现（失败分支）——
     * 用包装类型而不是 {@code boolean}，是为了不把「没写过」变成「写了 false」。
     */
    static final class IdCardAuthResult {

        final ResultConst resultConst;

        /** {@code null} = 不写该字段；非 {@code null} = 写 {@code isAdult}。 */
        final Boolean isAdult;

        private IdCardAuthResult(ResultConst resultConst, Boolean isAdult) {
            this.resultConst = resultConst;
            this.isAdult = isAdult;
        }

        /** 失败/不需要附带 {@code isAdult} 的结果。 */
        static IdCardAuthResult of(ResultConst resultConst) {
            return new IdCardAuthResult(resultConst, null);
        }

        /** 成功结果：附带当前用户是否成年。 */
        static IdCardAuthResult success(boolean isAdult) {
            return new IdCardAuthResult(UserResultConst.SUCCESS, Boolean.valueOf(isAdult));
        }
    }

    /**
     * 实名核验是否通过。<b>只有 {@link ValidateResult#ID_CARD_CORRECT} 算通过</b>。
     *
     * <p><b>为什么单独成方法</b>：判定与映射拆成纯函数，才能被用例逐值覆盖。原先这里是五个
     * 并列的 {@code if}，漏掉某个取值时会<b>静默落进成功路径</b>（复现条件：没配核验地址时
     * {@code VALIDATOR_INNER_ERROR} 不匹配任何分支，直接落到 {@code AccountDAO.insertIdCard}，
     * 等于没核验却写入身份证）。
     *
     * <p>并发：纯函数，无状态。
     *
     * @param validateResult 核验器返回的结果；{@code null} 视为不通过（失败关闭）
     */
    static boolean isValidatePassed(ValidateResult validateResult) {
        return validateResult == ValidateResult.ID_CARD_CORRECT;
    }

    /**
     * 把「未通过」的核验结果映射成客户端结果码（内部实现，不对外）。
     *
     * <p>两条映射需要特别说明：
     * <ul>
     *   <li>{@link ValidateResult#UN_DEFINE_THIRD_SERVICE_RESULT} 归
     *       {@link UserResultConst#THIRD_SERVICE_POST_FAIL}：问题在第三方返回的结构，
     *       不该让用户去改姓名或身份证；</li>
     *   <li>{@link ValidateResult#VALIDATOR_INNER_ERROR} 归 {@link UserResultConst#EXCEPTION}：
     *       这是服务端配置问题（没配地址 / 地址非法），不是用户的错。</li>
     * </ul>
     *
     * <p><b>兜底必须回失败码</b>：将来 {@link ValidateResult} 新增取值时，{@code default} 走
     * {@link UserResultConst#EXCEPTION}，宁可误报也不能落到写身份证的成功路径 ——
     * 失败开放（没核验却当通过）比误报危险得多。
     *
     * <p>并发：纯函数，无状态。
     *
     * @param validateResult 未通过的核验结果；{@code null} 按服务端异常处理
     * @throws IllegalArgumentException 传入 {@link ValidateResult#ID_CARD_CORRECT}
     *         —— 通过不是失败，调用方必须先用 {@link #isValidatePassed(ValidateResult)} 判定
     */
    static ResultConst toFailureResult(ValidateResult validateResult) {
        if (validateResult == null) {
            return UserResultConst.EXCEPTION;
        }
        switch (validateResult) {
            case NAME_OR_ID_CARD_ERROR:
                return UserResultConst.NAME_OR_ID_CARD_ERROR;
            case ID_CARD_NOT_EXISTS:
                return UserResultConst.ID_CARD_NOT_EXISTS;
            case PARAM_ERROR:
                return UserResultConst.PARAM_ERROR;
            case THIRD_SERVICE_POST_FAIL:
                return UserResultConst.THIRD_SERVICE_POST_FAIL;
            case ID_CARD_VALIDATE_EXCEPTION:
                return UserResultConst.EXCEPTION;
            case UN_DEFINE_THIRD_SERVICE_RESULT:
                return UserResultConst.THIRD_SERVICE_POST_FAIL;
            case VALIDATOR_INNER_ERROR:
                return UserResultConst.EXCEPTION;
            case ID_CARD_CORRECT:
                throw new IllegalArgumentException("<UserHandler> ID_CARD_CORRECT 不是失败结果，"
                        + "调用方必须先用 isValidatePassed 判定");
            default:
                return UserResultConst.EXCEPTION;
        }
    }

    IdCardAuthResult handleIdCardAuth(User user, String name, String idCard) {
        if (name == null || name.equals("") || name.length() > AddictionConst.MAX_REAL_NAME_LENGTH) {
            return IdCardAuthResult.of(UserResultConst.NAME_NOT_FORMAT);
        }
        if (!IdCardUtil.isIdCardRight(idCard)) {
            return IdCardAuthResult.of(UserResultConst.ID_CARD_NOT_FORMAT);
        }
        UserData userData = UserData.getUserData(user);
        String curIdCard = userData.getIdCard();
        if (IdCardUtil.isIdCardRight(curIdCard)) {
            return IdCardAuthResult.of(UserResultConst.HAD_AUTH_ID_CARD);
        }
        ValidateResult validateResult;
        try {
            validateResult = ConfigCaches.common().getValueAsBoolean(CommonConfigKeys.USE_ID_CARD_VALIDATOR.getKey(), true) ?
                    idCardValidator.validate(name, idCard) :
                    ValidateResult.ID_CARD_CORRECT;
        } catch (Exception e) {
            // 身份证校验服务是外部 HTTP 依赖，失败要留痕：原写法是 printStackTrace()，
            // 那条栈进的是 stdout，既不带用户标识也不带结果码，排查时无法定位是哪个请求。
            // 这里只记 userId 与异常，**不记姓名/身份证号**（个人信息不该进日志）。
            MainLogger.defaultLog.error("<UserHandler> 身份证校验服务调用失败，按 EXCEPTION 返回。userId={}",
                    user.getIdKey(), e);
            return IdCardAuthResult.of(UserResultConst.EXCEPTION);
        }
        if (!isValidatePassed(validateResult)) {
            return IdCardAuthResult.of(toFailureResult(validateResult));
        }
        AccountDAO.insertIdCard(AccountDAO.router(), userData.getAccountId(), name, idCard);
        UserDAO.updateUserDate(UserDAO.userDataCatalog(), user.getId(), idCard);
        userData.setIdCard(idCard);
        if (userData.isAdult()) {
            UserAddictionKickOutScheduler.instance.remPreventAddictionUser(user.getId());
        }
        return IdCardAuthResult.success(userData.isAdult());
    }

    ResultConst handlerUserBehavior(User user, int typeId) {
        EventBus.COMMON_SYN.post(new UserBehaviorEvent(user, typeId));
        return UserResultConst.SUCCESS;
    }
}
