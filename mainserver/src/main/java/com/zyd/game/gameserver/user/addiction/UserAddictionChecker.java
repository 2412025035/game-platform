package com.zyd.game.gameserver.user.addiction;

import com.zyd.game.gameserver.user.AccountDAO;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserData;
import com.zyd.game.misc.consts.AddictionConst;

import java.util.concurrent.locks.ReentrantLock;


/**
 * <b>防沉迷判定器</b>（内部实现，包内可见）：把「这个玩家还能玩多久」抽象成两种口径，
 * 由 {@code UserAddictionKickOutScheduler} 持有并周期性推进。
 *
 * <p><b>两种口径</b>：
 * <ul>
 *   <li>{@link HadAuthUserAddictionChecker}（已实名）：按 {@code idCard} 记当日在线毫秒
 *       （计数器键 {@code dot}，次日 0 点自动过期）。{@code getRemainPlayTimeMs()} 目前是
 *       「节假日能玩 → 给满一个检查周期，否则 0」—— 也就是<b>不按累计时长扣减</b>，
 *       真正的时长规则要靠 {@code AddictionConst}/{@code HolidayUtil} 那套（外部配置）。</li>
 *   <li>{@link UnAuthUserAddictionChecker}（未实名）：按「设备 {@code facilityId} + 账号」记体验毫秒
 *       （键 {@code fet} / {@code aet}），{@code getRemainPlayTimeMs()} 恒 {@code 0} ——
 *       即一旦进入判定就走踢人流程。</li>
 * </ul>
 *
 * <p><b>并发</b>：{@code latestRecordTimeMs} 是 {@code volatile}（调度线程写、判定读）；
 * {@link #recordOnlineTimeMs()} 用显式 {@link ReentrantLock}（{@code recordLock}）互斥
 * 「调度线程 {@code checkOnlineTime}」与「登录/注销线程 {@code recordOnlineTimeMs}」，
 * 防止两路同时按同一旧时间戳重复累加在线时长。
 *
 * <p><b>边界</b>：本类<b>不判断开关</b>（开关在 {@code UserAddictionKickOutScheduler#isEnableAddictionManager()}），
 * 也不关会话（踢人动作在 {@code UserAddictionKickOutType} 里）。构造时读 {@code UserData}，
 * 所以<b>必须先有登录态</b>，不要在未登录的用户上 new。
 */
abstract class UserAddictionChecker {

    protected final UserData userData;
    protected volatile long latestRecordTimeMs;
    private final ReentrantLock recordLock = new ReentrantLock();

    public UserAddictionChecker(User user) {
        this.userData = UserData.getUserData(user);
        this.latestRecordTimeMs = UserData.getUserData(user).getLatestLoginTime().getTime();
    }

    public UserAddictionChecker(UserData userData, long latestRecordTimeMs) {
        this.userData = userData;
        this.latestRecordTimeMs = latestRecordTimeMs;
    }

    public void recordOnlineTimeMs() {
        recordLock.lock();
        try {
            long nowMs = System.currentTimeMillis();
            long incTimeMs = Math.max(nowMs - latestRecordTimeMs, 0L);
            incOnlineTimeMs(incTimeMs);
            latestRecordTimeMs = nowMs;
        } finally {
            recordLock.unlock();
        }
    }

    public void checkOnlineTime() {
        recordOnlineTimeMs();
        long remainPlayTimeS = getRemainPlayTimeMs() / 1000;
        if (remainPlayTimeS <= 0) {
            getKickOutType().kickOut(userData.getUserId());
            return;
        }
        if (remainPlayTimeS < AddictionConst.CHECK_PERIOD_S) {
            getKickOutType().kickOut(userData.getUserId(), remainPlayTimeS);
        }
    }

    public abstract void incOnlineTimeMs(long incTimeMs);

    public abstract long getRemainPlayTimeMs();

    public abstract UserAddictionKickOutType getKickOutType();

    public static class HadAuthUserAddictionChecker extends UserAddictionChecker {

        private long todayOnlineTimeMs;

        public HadAuthUserAddictionChecker(User user) {
            super(user);
        }

        public HadAuthUserAddictionChecker(UserData userData, long latestRecordTimeMs) {
            super(userData, latestRecordTimeMs);
        }

        @Override
        public void incOnlineTimeMs(long incTimeMs) {
            UserAddictionDAO.instance.incTodayOnlineTimeMs(userData.getIdCard(), incTimeMs);
            todayOnlineTimeMs = UserAddictionDAO.instance.getTodayOnlineTimeMs(userData.getIdCard());
        }

        @Override
        public long getRemainPlayTimeMs() {
            return HolidayUtil.isUnAdultCanPlayNow() ? AddictionConst.CHECK_PERIOD_S * 1000 : 0;
        }

        @Override
        public UserAddictionKickOutType getKickOutType() {
            return UserAddictionKickOutType.IN_ADDICTION_TIME;
        }

    }

    public static class UnAuthUserAddictionChecker extends UserAddictionChecker {

        private long facilityExprTimeMs;
        private long accountExprTimeMs;

        private final String facilityId;

        public UnAuthUserAddictionChecker(User user) {
            super(user);
            UserData userData = UserData.getUserData(user);
            long accountId = userData.getAccountId();
            facilityId = AccountDAO.selectFacilityId(AccountDAO.router(), accountId);
        }

        @Override
        public void incOnlineTimeMs(long incTimeMs) {
            UserAddictionDAO.instance.incrFacilityExprTimeMs(facilityId, incTimeMs);
            facilityExprTimeMs = UserAddictionDAO.instance.getFacilityExprTimeMs(facilityId);
            UserAddictionDAO.instance.incAccountExprTimeMs(userData.getAccountId(), incTimeMs);
            accountExprTimeMs = UserAddictionDAO.instance.getAccountExprTimeMs(userData.getAccountId());
        }

        public long getRemainPlayTimeMs() {
            return 0;
        }

        @Override
        public UserAddictionKickOutType getKickOutType() {
            return UserAddictionKickOutType.EXPR_TIME_NOT_ENOUGH;
        }

    }
}
