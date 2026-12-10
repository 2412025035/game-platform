package com.zyd.game.gameserver.user.login;

import com.zyd.game.base.util.Strings;
import com.zyd.game.gameserver.config.ConfigCaches;
import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.constant.TimeScope;
import com.zyd.game.gameserver.event.EventBus;
import com.zyd.game.gameserver.event.user.UserLoginEvent;
import com.zyd.game.gameserver.event.user.UserLogoutEvent;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.user.AccountDAO;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserConst;
import com.zyd.game.gameserver.user.UserConstTextIdHelper;
import com.zyd.game.gameserver.user.UserData;
import com.zyd.game.gameserver.user.UserHandler;
import com.zyd.game.gameserver.user.UserImpl;
import com.zyd.game.gameserver.user.UserLocationInfo;
import com.zyd.game.gameserver.user.UserManager;
import com.zyd.game.gameserver.user.UserResponses;
import com.zyd.game.gameserver.user.UserResultConst;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.gameserver.user.addiction.UserAddictionKickOutScheduler;
import com.zyd.game.gameserver.user.job.SessionHelper;
import com.zyd.game.gameserver.user.mark.UserMarkDao;
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.misc.consts.CommonConfigKeys;

/**
 * 登录注册的<b>业务主体</b>：取/建 User、顶号判定、置已验证、发登录回包、派发登录事件。
 *
 * <p><b>谁驱动它</b>：{@link LocalRegisterDriver} 在会话 lane 上按「校验 → 注册 / 失败回包」
 * 调用 {@link LoginRegisterPlan} 的三个方法。本类只负责业务，不决定在哪个线程跑。
 *
 * <p><b>并发</b>：必须在同一会话的串行上下文里执行（lane 的 {@code submit}）；
 * 本类不加锁，也不假设不同会话之间串行。
 */
public abstract class AbstractLoginRegistrar implements LoginRegisterPlan {
    /**
     * 本次登录对应的引擎会话。
     *
     * <p><b>2026-11-16 起直接持有引擎会话</b>：原先持有外部的 {@code SerializableSession}
     * （userjob 传输用），它只被用来取 ip、打日志与算 job session 标识；后两者随 userjob 删除，
     * ip 从引擎会话直接取。序列化需求也随之消失 —— 登录注册只在会话 lane 上本地执行。
     */
    private final com.zyd.game.engine.api.session.Session session;
    protected final UserLoginParam userLoginParam;

    /**
     * 校验阶段解析出的「实际要登录的区号」：0 表示没有重定向。
     *
     * <p>只在 {@link #validate} → {@link #register} 这条同会话串行路径上传递，不需要同步。
     * 为什么不在 {@link UserLoginParam#zoneId} 上改：那是 {@code final}，而且它代表「客户端上报的值」，
     * 把它改掉会让日志与排障失去「客户端到底报了哪个区」这个事实。
     */
    private int redirectedZoneId;

    public AbstractLoginRegistrar(com.zyd.game.engine.api.session.Session session, UserLoginParam userLoginParam) {
        this.session = session;
        this.userLoginParam = userLoginParam;
    }

    public boolean isTest() {
        return userLoginParam.isTest();
    }

    private LoginRegisterPlan.Validation validateLogin() {
        this.beforeRegister();
        //验证客户端版本是否匹配，目前只作用于微信小程序
        String loginClientVersion = userLoginParam.clientVersion;
        final String os = userLoginParam.os;
        String clientVersion = ConfigCaches.common().getValueAsString(CommonConfigKeys.WECHAT_CLIENT_VERSION.getKey(), "");
        if ("wechat_game".equals(os) && Strings.isNotEmpty(loginClientVersion) && !clientVersion.contains(loginClientVersion)) {
            return LoginRegisterPlan.Validation.failed(UserResultConst.CLIENT_VERSION_IS_WRONG, UserConstTextIdHelper.CLIENT_VERSION_IS_WRONG);
        }
        int zoneId = userLoginParam.zoneId;
        // 验证岛对不对
        Zone zone = zoneId <= 0 ? ZoneService.instance.getDefaultZone() : ZoneService.instance.getZone(zoneId);
        if (zone == null && zoneId > 0) {
            // 老区号已被合服：老行 IsUsing=0 不再加载，直接查会得到 null 并回 PARAM_ERROR(101)，
            // 与「区服不存在」无法区分。这里按合服记录把老区号重定向到目标单元里本进程活着的区服；
            // 客户端从登录回包里拿到新 zoneId（无感迁移）。
            Integer redirected = ZoneService.instance.resolveZoneIdAfterMerge(zoneId);
            if (redirected != null) {
                zone = ZoneService.instance.getZone(redirected);
                if (zone != null) {
                    this.redirectedZoneId = redirected.intValue();
                    MainLogger.defaultLog.info("<AbstractLoginRegistrar> 老区号已合服，重定向到目标区："
                            + "oldZoneId={} newZoneId={}", zoneId, redirected);
                }
            }
        }
        if (zone == null) {
            return LoginRegisterPlan.Validation.failed(UserResultConst.PARAM_ERROR, UserConstTextIdHelper.LOGIN_PROMPT_ZONE_NOT_EXIST);
        } else if (zone.isUserFull()) {
            return LoginRegisterPlan.Validation.failed(UserResultConst.ZONE_IS_FULL, UserConstTextIdHelper.LOGIN_PROMPT_ZONE_IS_FULL);
        } else if (!zone.isOpen()) {
            return LoginRegisterPlan.Validation.failed(UserResultConst.ZONE_UNOPEN, UserConstTextIdHelper.LOGIN_PROMPT_ZONE_UNOPEN);
        } else if (zone.isWillDestroy()) {
            return LoginRegisterPlan.Validation.failed(UserResultConst.ZONE_IS_CLOSING, UserConstTextIdHelper.LOGIN_PROMPT_ZONE_IS_CLOSING);
        }
        // 归属闸：正在排空/已失权的单元不接新登录。没有归属记录（P0 静态口径）放行。
        LoginPlacementGate.Decision placement = LoginPlacementGate.check(zone.getZoneResourceId());
        if (placement == LoginPlacementGate.Decision.MIGRATING) {
            // 复用 ZONE_IS_CLOSING：客户端已经会处理这个码；新增码需要客户端同步，P1 不做。
            return LoginRegisterPlan.Validation.failed(UserResultConst.ZONE_IS_CLOSING,
                    UserConstTextIdHelper.LOGIN_PROMPT_ZONE_IS_CLOSING);
        }
        if (placement == LoginPlacementGate.Decision.NOT_OWNER) {
            // 没有重定向协议：明确拒绝，不假装登录成功（玩家应去新主）。
            return LoginRegisterPlan.Validation.failed(UserResultConst.CAN_NOT_LOGIN,
                    UserConstTextIdHelper.CAN_NOT_LOGIN);
        }
        String disableLoginZone = ConfigCaches.common().getValueAsString(CommonConfigKeys.DISABLE_LOGIN_ZONE.getKey(), "").trim();
        if ("*".equals(disableLoginZone)){
            return LoginRegisterPlan.Validation.failed(UserResultConst.CAN_NOT_LOGIN, UserConstTextIdHelper.CAN_NOT_LOGIN);
        } else if (Strings.isNotEmpty(disableLoginZone)){
            if (Strings.splitToInts(disableLoginZone, "#").contains(zone.getZoneId())) {
                return LoginRegisterPlan.Validation.failed(UserResultConst.CAN_NOT_LOGIN, UserConstTextIdHelper.CAN_NOT_LOGIN);
            }
        }
        // 预处理登录参数
        ResultConst preprocessResult = userLoginParam.preprocess(zone);
        if (!preprocessResult.isSuccess()) {
            int failTextUId = UserConstTextIdHelper.LOGIN_PROMPT_LOGIN_PARAM_WRONG;
            if (preprocessResult == UserResultConst.SESSION_WRONG) {
                failTextUId = UserConstTextIdHelper.LOGIN_PROMPT_SESSION_WRONG;
            } else if (preprocessResult == UserResultConst.LOGIN_OUT_DATE) {
                failTextUId = UserConstTextIdHelper.LOGIN_PROMPT_SESSION_OUTDATE;
            }
            return LoginRegisterPlan.Validation.failed(preprocessResult, failTextUId);
        }
        // 获取userId
        final long userId = userLoginParam.getUserId();
        //判断是否登录受限
        if (loginLimit(userId, session.getIP())) {
            return LoginRegisterPlan.Validation.failed(UserResultConst.ZONE_IS_CLOSING, UserConstTextIdHelper.LOGIN_PROMPT_ZONE_IS_CLOSING);
        }
        // 判断是否可登录目标服
        if (!zone.isUserInZone(userId)) {
            return LoginRegisterPlan.Validation.failed(UserResultConst.USER_NOT_EXISTS, UserConstTextIdHelper.LOGIN_PROMPT_USER_NOT_EXISTS);
        }
        // 判断用户状态
        return userLoginParam.registerValidate();
    }

    public String translateText(int textUId) {
        return UserConstTextIdHelper.translateToText(textUId);
    }

    void notifyLoginFailAndCloseSession(com.zyd.game.engine.api.session.Session session, ResultConst resultConst, String failMsg) {
        try {
            try {
                if (session != null) {
                    try {
                        UserResponses.sendLoginFailResponse(resultConst, failMsg, session, userLoginParam.isTest());
                    } finally {
                        UserHandler.sessionCloser().closeSessionAsyn(session,
                                UserConst.SESSION_CLOSE_REASON_LOGIN_FAIL, UserConst.KICK_OUT_DELAY_MS);
                    }
                }
            } finally {
                this.notifyRegisterFailed(resultConst.getId());
            }
        } catch (Throwable t) {
            MainLogger.defaultLog.error("<AbstractLoginRegistrar> notifyLoginFailAndCloseSession error,session={},resultConst={},failMsg={}",
                    session, resultConst, failMsg, t);
        }
    }

    protected void notifyRegisterFailed(int resultConst) {
    }

    /**
     * 登录注册的<b>业务主体</b>：取/建 User、顶号判定、置已验证、发登录成功回包、派发事件。
     *
     * <p><b>谁负责编排</b>：{@link LocalRegisterDriver} 在会话 lane 上按「校验 → 注册 / 失败回包」
     * 调用本类（{@link LoginRegisterPlan}）。原先还有一条 userjob 编排路径，已于 2026-11-16 删除。
     *
     * <p><b>并发</b>：必须在「同一会话的串行上下文」里调用（引擎 lane 的 {@code submit}）。
     * 本方法不加锁，也不假设不同会话之间串行。
     */
    final void doRegisterLocal(LoginSessionHandle sessionHandle, String preMachineLocationInfo) {
        com.zyd.game.engine.api.session.Session session = sessionHandle.engineSession();
        try {
            if (session.isWillClose()) { //此刻未close
                this.notifyRegisterFailed(UserResultConst.USER_SESSION_ALREADY_REMOVE.getId());
                return;
            }
            //
            UserImpl user = null;
            long loginTimeMS;
            // 校验阶段可能把「已合服的老区号」重定向到目标区；注册必须用同一个区，
            // 否则会拿到 null 或另一个区（重定向后客户端拿到的新 zoneId 以登录回包为准）。
            int effectiveZoneId = this.redirectedZoneId > 0 ? this.redirectedZoneId : this.userLoginParam.zoneId;
            Zone zone = ZoneService.instance.getZone(effectiveZoneId);
            if (zone == null) {
                // 校验到注册之间发生热更把该区服重建掉了：按「区服不存在」失败，不要往下走成 NPE。
                notifyLoginFailAndCloseSession(session, UserResultConst.PARAM_ERROR,
                        translateText(UserConstTextIdHelper.LOGIN_PROMPT_ZONE_NOT_EXIST));
                return;
            }
            final long userId = this.userLoginParam.getUserId();
            if (zone.isWillDestroy()) {
                notifyLoginFailAndCloseSession(session, UserResultConst.ZONE_IS_CLOSING, translateText(UserConstTextIdHelper.LOGIN_PROMPT_ZONE_IS_CLOSING));
                return;
            }
            // 先从离线缓存中查找User对象
            user = UserManager.instance.takeOfflineUser(userId, preMachineLocationInfo);
            if (user == null) {
                user = new UserImpl(userId);
            }
            if (!UserManager.instance.login(user)) {
                notifyLoginFailAndCloseSession(session, UserResultConst.LOGIN_BE_PREEMPTED,
                        translateText(UserConstTextIdHelper.TEXT_UID_LOGIN_PROMPT_BE_PREEMPTED));
                return;
            }
            user.login(session, zone, isActivateUser());
            // 设置session状态
            sessionHandle.bindObject(User.class, user);
            session.setValidated();
            // 登录成功回包要带一个「请求序号种子」，客户端会把它当作自己下一条请求的序号基准。
            // 序号校验本身未接线（引擎侧生成器恒返回 0、校验等价于「客户端必须报 0」），
            // 所以这里只生成一个值放进回包，不装任何生成器 —— 装生成器的那条路（只对旧引擎会话
            // 生效）已随旧引擎退出删除。
            long rqstMsgSeed = 0L;
            //
            loginTimeMS = System.currentTimeMillis();
            UserData userData = UserData.getUserData(user);
            long latestLoginTimeMS = userData.getLatestLoginTime().getTime();
            long latestLogoutTimeMS = userData.getLatestLogoutTime().getTime();
            userData.updateOnUserLogin(user, loginTimeMS, this.userLoginParam.deviceInfo, this.userLoginParam.clientVersion, this.userLoginParam.os);
            // 注册一下用户的位置（自有实现，语义与外部 UserLocationHelper 逐字节一致：
            // 同时写当前与上一次位置，值是 zoneResourceId_zoneId_hostPort）。
            SessionHelper.registerUserLocation(user.getId(), zone.getZoneResourceId(), zone.getZoneId(), UserLocationInfo.getCurrentUserLocation());
            // 加入防沉迷管理
            if (!userData.isAdult() && userData.needPreventAddiction()) {
                UserAddictionKickOutScheduler.instance.addPreventAddictionUser(user);
            }
            // 派发事件
            long dateBeginTimeMs = TimeScope.SERVER_DAILY_REFRESH.getBeginDateTime().getTime();
            UserMarkDao.incDailyLoginCount(userId, dateBeginTimeMs);
            int dailyLoginCount = UserMarkDao.getDailyLoginCount(userId, dateBeginTimeMs);
            UserLoginEvent userLoginEvent = new UserLoginEvent(user, loginTimeMS, userLoginParam.reconnect, userLoginParam.clientVersion,
                    userLoginParam.deviceInfo, userLoginParam.os, dailyLoginCount);
            EventBus.COMMON_SYN.post(userLoginEvent);
            // 账号登录次数照旧累加（AccountDAO.incAccountLogin 有 DB 副作用，
            // 原来只把返回值拿去给统计用；去掉统计不能连累加一起去掉，否则「首次登录」判断会一直为真）。
            //
            // 必须自己吞掉异常：原代码把这一句放在统计的 try/catch 里，DB 写失败只记日志、
            // 登录照常成功；迁入后它落到外层 catch，会把「非关键统计失败」升级成
            // notifyLoginFailAndCloseSession(ZONE_IS_CLOSING) —— 玩家被踢下线，
            // 提示却是「区服正在关闭」，与真实原因完全无关（2026-10-28 T01 修）。
            try {
                AccountDAO.incAccountLogin(userData.getAccountId());
            } catch (Throwable t) {
                MainLogger.defaultLog.error("<AbstractLoginRegistrar> incAccountLogin failed, accountId={}",
                        userData.getAccountId(), t);
            }
            // 业务接入点：登录后的行为打点 / 数据采集 / 统计上报（迁移前由四条玩法与运营统计调用组成），
            // 迁入 platform 时全部移除 —— 它们都属于具体玩法与运营统计，不在基础架构范围内。
            // 接回时在这里加，而不是散到调用方：这一段是"登录成功"的唯一汇聚点，
            // 散出去会出现"某个入口漏打点"这种只在数据侧才看得出来的问题。
            UserResponses.sendLoginOKResponse(user, session, user.getZone(), userData, rqstMsgSeed, latestLoginTimeMS, latestLogoutTimeMS,
                    userLoginParam.isTest());
            afterLoginSuc(user, session);
        } catch (Throwable t) {
            MainLogger.defaultLog.error("<AbstractLoginRegistrar> doRegister occur error sessionHandle={} preMachineLocationInfo={}",
                    sessionHandle, preMachineLocationInfo, t);
            notifyLoginFailAndCloseSession(session, UserResultConst.ZONE_IS_CLOSING, translateText(UserConstTextIdHelper.LOGIN_PROMPT_ZONE_IS_CLOSING));
        }
    }

    protected abstract boolean isActivateUser();

    protected void beforeRegister() {
    }

    protected void afterLoginSuc(User user, com.zyd.game.engine.api.session.Session session) {
    }

    // ---------------------------------------------------------------- 自有契约（lane 驱动用）

    /**
     * {@link LoginRegisterPlan#validate}：登录前置校验（版本 / 区服 / 参数 / 限流 / 用户状态）。
     *
     * <p><b>为什么不再包一层外部结果</b>：userjob 已删，校验直接产出自有
     * {@link LoginRegisterPlan.Validation}；原先「外部结果 → 自有结果」的转换连同
     * {@code jobSessionIdentifier} 字段一起消失。
     */
    @Override
    public LoginRegisterPlan.Validation validate(LoginSessionHandle sessionHandle) {
        return validateLogin();
    }

    /**
     * {@link LoginRegisterPlan#onRejected}：失败回调（回包 + 关会话）。
     *
     * <p><b>只有这一份实现</b>：失败回调要保证「回包一定发出、会话一定关闭」，
     * 两份实现迟早有一份漏掉其中一步，而漏掉的现象是「客户端一直等到超时、服务端没有错误日志」。
     */
    @Override
    public void onRejected(LoginSessionHandle sessionHandle, ResultConst resultConst, int failTextUId) {
        notifyLoginFailAndCloseSession(sessionHandle.engineSession(), resultConst, translateText(failTextUId));
    }

    /** {@link LoginRegisterPlan#register}：注册主体。 */
    @Override
    public void register(LoginSessionHandle sessionHandle, String preMachineLocationInfo) {
        doRegisterLocal(sessionHandle, preMachineLocationInfo);
    }

    /**
     * 会话关闭后的清理：通知 {@code ISessionCloseListener}、把用户标离线并放回离线缓存。
     *
     * <p><b>为什么参数是 engine-api 会话</b>：调用方是 {@code UserRuntime.onSessionClose}
     * （由 {@code EngineRuntimeExtension} 订阅会话关闭），它拿到的就是引擎会话。
     * 写成两个重载会让
     * 「按值摘除」这类守卫各写一份，迟早有一份漏掉（漏掉的表现是：迟到的旧会话关闭把已经重新登录的
     * 用户标成离线，并把他的对象塞回离线缓存 —— 新会话还在用同一个对象）。
     *
     * <p><b>并发</b>：由「会话关闭」这条串行路径调用（同一会话只关一次）；{@code UserManager.logout}
     * 内部按值摘除，重复调用返回 {@code false} 并被忽略。
     */
    public static void doCloseIOSession(com.zyd.game.engine.api.session.Session session, String reason) {
        MainLogger.defaultLog.debug("<AbstractLoginRegistrar> start handle doCloseIOSession session={} reason={}", session, reason);
        handleSessionCloseListenerRelate(session, reason);
        handleUserRelate(session, reason);
        MainLogger.defaultLog.debug("<AbstractLoginRegistrar> end handle doCloseIOSession session={} reason={}", session, reason);
    }

    private static void handleSessionCloseListenerRelate(com.zyd.game.engine.api.session.Session session, String reason) {
        try {
            final ISessionCloseListener sessionCloseListener = session.getPropValue(ISessionCloseListener.class);
            if (sessionCloseListener != null) {
                sessionCloseListener.onSessionClose(session, reason);
            }
        } catch (Throwable t) {
            MainLogger.defaultLog.error("<AbstractLoginRegistrar> handleSessionCloseListenerRelate error,session={},reason={}", session, reason, t);
        }
    }

    private static void handleUserRelate(com.zyd.game.engine.api.session.Session session, String reason) {
        UserImpl user = session.getPropValue(User.class);
        if (user == null) { // 未登陆/管理员都没有User对象
            return;
        }
        // 先用「按值摘除」抢下这次关闭：只有在线表里存的确实是这个用户对象时才继续。
        // 迟到/重复的旧会话关闭在这里返回 false —— 若继续往下走，会把已经重新登录的用户
        // 标成离线、并把他的对象塞回离线缓存（新会话还在用同一个对象）。
        // 顺序说明：摘除放在派发 UserLogoutEvent 之前，是为了让整段下线处理只有一个入口守卫；
        // 代价是事件订阅者看到用户已不在在线表里（目前两个订阅者都只用 event.user，不查在线表）。
        if (!UserManager.instance.logout(user)) {
            MainLogger.defaultLog.warn("<AbstractLoginRegistrar> 忽略迟到或重复的会话关闭：user={} session={} reason={}",
                    user, session, reason);
            session.removePropValue(User.class);
            return;
        }
        user.setWillLogout();
        long logoutTimeMS = System.currentTimeMillis();
        EventBus.COMMON_SYN.post(new UserLogoutEvent(user, reason, logoutTimeMS));
        SessionHelper.clearSession(user);
        session.removePropValue(User.class);
        user.logout();
        user.setOffline();
        // 放到离线缓存中，下次重用
        UserManager.instance.putBackOfflineUser(user);
    }

    private boolean loginLimit(long userId, String ip) {
        boolean enableLimitLogin = ConfigCaches.common().getValueAsBoolean(CommonConfigKeys.ENABLE_LIMIT_LOGIN.getKey(), false);
        if (!enableLimitLogin) {
            return false;
        }
        UserData userData = UserService.instance.getUserData(userId);
        if(userData == null){
            return true;
        }
        long accountId = userData.getAccountId();
        String accountIdWhiteList = ConfigCaches.common().getValueAsString(CommonConfigKeys.ACCOUNT_ID_WHITE_LIST.getKey(), "");
        if (Strings.isNotEmpty(accountIdWhiteList) && Strings.split2List(accountIdWhiteList, "#").contains(String.valueOf(accountId))) {
            return false;
        }
        String ipWhiteList = ConfigCaches.common().getValueAsString(CommonConfigKeys.IP_WHITE_LIST.getKey(), "");
        return Strings.isEmpty(ipWhiteList) || !Strings.split2List(ipWhiteList, "#").contains(ip);
    }

}
