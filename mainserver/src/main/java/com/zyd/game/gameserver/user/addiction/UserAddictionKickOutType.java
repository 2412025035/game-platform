package com.zyd.game.gameserver.user.addiction;

import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.scheduler.SchedulerManager;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserConst;
import com.zyd.game.gameserver.user.UserData;
import com.zyd.game.gameserver.user.UserHandler;
import com.zyd.game.gameserver.user.UserManager;
import com.zyd.game.gameserver.user.UserResponses;
import com.zyd.game.gameserver.user.idcard.IdCardUtil;

import java.util.Date;
import java.util.concurrent.TimeUnit;

enum UserAddictionKickOutType {

    EXPR_TIME_NOT_ENOUGH("体验时间不足", 1) {
        @Override
        public boolean needKickOutAfterDelay(UserData userData) {
            return !IdCardUtil.isIdCardRight(userData.getIdCard());
        }
    },
    IN_ADDICTION_TIME("处于防沉迷时间段", 2) {
        @Override
        public boolean needKickOutAfterDelay(UserData userData) {
            return !IdCardUtil.isAdult(new Date(), userData.getIdCard());
        }
    },
    ;

    private final String closeSessionReason;
    private final int notifyReason;

    UserAddictionKickOutType(String closeSessionReason, int notifyReason) {
        this.closeSessionReason = closeSessionReason;
        this.notifyReason = notifyReason;
    }

    public void kickOut(long userId) {
        User user = UserManager.instance.getOnlineUserByUserId(userId);
        if (user == null) {
            return;
        }
        kickOut(user);
    }

    public void kickOut(long userId, long delayS) {
        if (delayS <= 0) {
            kickOut(userId);
            return;
        }
        Runnable kickOutJob = () -> {
            User user = UserManager.instance.getOnlineUserByUserId(userId);
            if (user == null) {
                return;
            }
            UserData userData = UserData.getUserData(user);
            // 登录时长小于延迟,说明任务已过期
            if (System.currentTimeMillis() - userData.getLatestLoginTime().getTime() < delayS * 1000) {
                return;
            }
            // 判断其他因素
            if(needKickOutAfterDelay(userData)) {
                kickOut(user);
            }
        };
        SchedulerManager.Schedulor.register(new JobContext(kickOutJob,
                ScheduleType.Once, delayS, 1, TimeUnit.SECONDS, this));
    }

    public void kickOut(User user) {
        UserResponses.sendKickOut4AddictionNotify(notifyReason, user);
        UserHandler.sessionCloser().closeSessionAsyn(user, closeSessionReason, UserConst.KICK_OUT_DELAY_MS);
    }

    protected abstract boolean needKickOutAfterDelay(UserData userData);

}
