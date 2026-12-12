package com.zyd.game.gameserver.user.record;

import com.zyd.game.base.util.Dates;
import com.zyd.game.gameserver.constant.TimeScope;
import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.gameserver.user.record.UserLoginRecordDAO.UserLoginRecordBean;

import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

public class UserLoginRecord {

    private static final long BASE_START_TIME_MS;
    private static final long PERIOD_MS = 24 * 3600 * 1000L;
    private static final int RECORD_LENGTH = 64;

    static {
        // 日索引的锚点 = 2000-01-01 + 服务器刷新时刻。时刻部分取自 TimeScope（唯一来源），
        // 不要硬编码 08:00 —— 刷新时间改了而这里没改，会让「登录日索引」与其它按服务器日算的功能错开一天。
        java.time.LocalTime refresh = TimeScope.SERVER_DAILY_REFRESH.getRefreshTimeOfDay();
        Calendar c = Calendar.getInstance();
        c.setTime(Dates.parseYMDHMS("2000-01-01 00:00:00"));
        c.set(Calendar.HOUR_OF_DAY, refresh.getHour());
        c.set(Calendar.MINUTE, refresh.getMinute());
        c.set(Calendar.SECOND, refresh.getSecond());
        c.set(Calendar.MILLISECOND, 0);
        BASE_START_TIME_MS = c.getTimeInMillis();
    }

    private final User user;
    private final Map<Integer, Record> loginRecordMap;
    private int consecutiveLoginDays; // 缓存连续登录天数

    private UserLoginRecord(User user) {
        this.user = user;
        List<UserLoginRecordBean> beanList = UserLoginRecordDAO.selectUserLoginRecord(user.getId());
        Map<Integer, Record> loginRecordMap = new HashMap<>(beanList.size());
        for (UserLoginRecordBean bean : beanList) {
            loginRecordMap.put(bean.loginIndex, new Record(bean.loginRecord));
        }
        this.loginRecordMap = loginRecordMap;
        initializeConsecutiveLoginDays();
    }

    public static JobContext createJobContext() {
        long delay = TimeScope.SERVER_DAILY_REFRESH.getDiffSeconds() * 1000L + 30_000L;// 距下次刷新约 30 秒时
        long period = 24 * 60 * 60 * 1000L;
        return new JobContext(new Runnable() {
            @Override
            public void run() {
                // 不直接获取User对象列表，因为有可能处理过程中，玩家就已经下线了
                List<Long> onlineUserIdList = UserService.instance.getOnlineUserIdList();
                Date todayDate = Dates.todayDate();
                long zeroTimeMS = todayDate.getTime();
                for (Long userId : onlineUserIdList) {
                    User user = UserService.instance.getOnlineUserByUserId(userId);
                    if (user != null) {
                        UserLoginRecord userLoginRecord = getUserLoginRecordMaybeNull(user);
                        if (userLoginRecord != null) {
                            userLoginRecord.trySetLoginAtTheDay(zeroTimeMS);
                        }
                    }
                }
            }
        }, ScheduleType.AtFixedRate, delay, period, TimeUnit.MILLISECONDS, "UserLoginRecord");
    }

    public static UserLoginRecord getUserLoginRecord(User user) {
        return user.getUserPropNotNull(UserPropKey.USER_LOGIN_RECORD, UserLoginRecord::new);
    }

    public static UserLoginRecord getUserLoginRecordMaybeNull(User user) {
        return user.getUserPropMaybeNull(UserPropKey.USER_LOGIN_RECORD);
    }

    private void initializeConsecutiveLoginDays() {
        long dayMS = System.currentTimeMillis();
        trySetLoginAtTheDay(dayMS);
        consecutiveLoginDays = 0;
        while (hasLoginAtTheDayNotMark(dayMS)) {
            consecutiveLoginDays++;
            dayMS -= PERIOD_MS;
        }
    }

    /**
     * 获取玩家连续登录天数
     *
     * @return 连续登录天数
     */
    public int getConsecutiveLoginDays() {
        long todayTimeMS = TimeScope.SERVER_DAILY_REFRESH.getBeginDateTime().getTime();
        hasLoginAtTheDayWithMark(todayTimeMS);
        return consecutiveLoginDays;
    }

    public int getCumulatedLoginDays() {
        return getLoginDays(BASE_START_TIME_MS);
    }

    public int getLoginDays(long startTimeMS) {
        return getLoginDays(startTimeMS, System.currentTimeMillis());
    }

    public int getLoginDays(long startTimeMS, long endTimeMS) {
        if (startTimeMS > endTimeMS) {
            throw new IllegalArgumentException(String.format("<UserLoginRecord> startTimeMS > endTimeMS! startTimeMS:%s, endTimeMS:%s", startTimeMS, endTimeMS));
        }
        long toDayRefreshMs = TimeScope.SERVER_DAILY_REFRESH.getBeginDateTime().getTime();
        long escapedTimeMS0 = startTimeMS - BASE_START_TIME_MS;
        long escapedTimeMS1 = endTimeMS - BASE_START_TIME_MS;
        if (escapedTimeMS0 < 0 || escapedTimeMS1 < 0) {
            return 0;
        }
        long loginDays0 = escapedTimeMS0 / PERIOD_MS;
        int loginIndex0 = (int) (loginDays0 / RECORD_LENGTH);
        int loginOffset0 = (int) (loginDays0 % RECORD_LENGTH);
        long loginDays1 = escapedTimeMS1 / PERIOD_MS;
        int loginIndex1 = (int) (loginDays1 / RECORD_LENGTH);
        int loginOffset1 = (int) (loginDays1 % RECORD_LENGTH);
        int loginDays = getLoginDays(loginIndex0, loginOffset0, loginIndex1, loginOffset1);
        if (toDayRefreshMs >= startTimeMS && toDayRefreshMs <= endTimeMS && !hasLoginAtTheDayNotMark(toDayRefreshMs)) {
            this.trySetLoginAtTheDay(toDayRefreshMs);
            loginDays++;
        }
        return loginDays;
    }

    private int getLoginDays(int loginIndex0, int loginOffset0, int loginIndex1, int loginOffset1) {
        int loginDays = 0;
        for (int index = loginIndex0; index <= loginIndex1; index++) {
            Record record = loginRecordMap.get(index);
            if (record == null) {
                continue;
            }
            int offsetBegin = index == loginIndex0 ? loginOffset0 : 0;
            int offsetEnd = index == loginIndex1 ? loginOffset1 : (RECORD_LENGTH - 1);
            for (int offset = offsetBegin; offset <= offsetEnd; offset++) {
                if (record.isMark(offset)) {
                    loginDays++;
                }
            }
        }
        return loginDays;
    }

    public boolean hasLoginAtTheDayWithMark(long timeMS) {
        boolean loginAtTheDay = hasLoginAtTheDayNotMark(timeMS);
        long toDayRefreshMs = TimeScope.SERVER_DAILY_REFRESH.getBeginDateTime().getTime();
        if (!loginAtTheDay && timeMS >= toDayRefreshMs && ((timeMS - toDayRefreshMs) < PERIOD_MS)) {
            this.trySetLoginAtTheDay(toDayRefreshMs);
            loginAtTheDay = true;
        }
        return loginAtTheDay;
    }

    private boolean hasLoginAtTheDayNotMark(long timeMS) {
        long escapedTimeMS = timeMS - BASE_START_TIME_MS;
        if (escapedTimeMS < 0) {
            return false;
        }
        long loginDays = escapedTimeMS / PERIOD_MS;
        int loginIndex = (int) (loginDays / RECORD_LENGTH);
        int loginOffset = (int) (loginDays % RECORD_LENGTH);
        Record record = loginRecordMap.get(loginIndex);
        return record != null && record.isMark(loginOffset);
    }

    private void trySetLoginAtTheDay(long timeMS) {
        long escapedTimeMS = timeMS - BASE_START_TIME_MS;
        if (escapedTimeMS < 0) {
            throw new IllegalArgumentException(String.format("<UserLoginRecord> timeMS < BASE_START_TIME_MS! timeMS:%s, baseStartTimeMS:%s", timeMS,
                    BASE_START_TIME_MS));
        }
        long loginDays = escapedTimeMS / PERIOD_MS;
        int loginIndex = (int) (loginDays / RECORD_LENGTH);
        int loginOffset = (int) (loginDays % RECORD_LENGTH);
        Record record = loginRecordMap.get(loginIndex);
        if (record == null) {
            record = new Record(0);
            loginRecordMap.put(loginIndex, record);
        }
        if (record.mark(loginOffset)) {
            // 更新连续登录天数
            long yesterdayTimeMS = timeMS - PERIOD_MS;
            if (hasLoginAtTheDayWithMark(yesterdayTimeMS)) {
                consecutiveLoginDays++;
            } else {
                consecutiveLoginDays = 1;
            }

            UserLoginRecordDAO.insertOrUpdateUserLoginRecord(user.getId(), loginIndex, record.value.get());
        }
    }

    public void updateOnUserLogin(long timeMS) {
        if (!hasLoginAtTheDayWithMark(timeMS)) {
            trySetLoginAtTheDay(timeMS);
        }
    }

    private static class Record {
        /**
         * 用 CAS 位掩码替代 {@code synchronized}，保证同一天的登录标记只成功置位一次。
         */
        private final AtomicLong value;

        public Record(long value) {
            this.value = new AtomicLong(value);
        }

        public boolean isMark(int offset) {
            return (value.get() & (1L << offset)) != 0;
        }

        public boolean mark(int offset) {
            long mask = 1L << offset;
            while (true) {
                long current = value.get();
                if ((current & mask) != 0) {
                    return false;
                }
                if (value.compareAndSet(current, current | mask)) {
                    return true;
                }
            }
        }
    }

}
