package com.zyd.game.gameserver.user.mark;

import com.zyd.game.base.util.Dates;
import com.zyd.game.gameserver.constant.TimeScope;
import com.zyd.game.gameserver.counter.Counter;
import com.zyd.game.gameserver.counter.CounterProvider;
import com.zyd.game.misc.key.CounterKeys;

import java.util.Date;
import java.util.concurrent.TimeUnit;

/**
 * 用户标记的读写入口：{@code nu} / {@code ld} / {@code ts} / {@code dlc} 四个键都存在用户库计数器里。
 *
 * <p>过期时间按用途分开：{@code nu} 用 {@code TimeScope.EVERY_DAY_AM_0}（每日 0 点），
 * {@code dlc} 用「当天起点 + 1 天」；{@code ld} / {@code ts} 不设过期。
 */

public class UserMarkDao {

    private static final String NEED_UPDATE_KEY = "nu";
    private static final String LOGIN_DAYS_KEY = "ld";
    private static final String TOTAL_SCORE_KEY = "ts";
    private static final String DAILY_LOGIN_COUNT = "dlc";

    public static boolean needUpdate(long userId) {
        Counter userDbCounter = CounterProvider.instance().getUserDbCounter();
        String key = CounterKeys.USER_MARK.buildKey(NEED_UPDATE_KEY);
        return userDbCounter.getInt(userId, key) < 1;
    }

    public static void setNeedUpdate(long userId) {
        Counter userDbCounter = CounterProvider.instance().getUserDbCounter();
        String key = CounterKeys.USER_MARK.buildKey(NEED_UPDATE_KEY);
        userDbCounter.setAndExpireAtTimestamp(userId, key, 1, TimeScope.EVERY_DAY_AM_0.getTimestamp());
    }

    public static int getTotalScore(long userId) {
        Counter userDbCounter = CounterProvider.instance().getUserDbCounter();
        String key = CounterKeys.USER_MARK.buildKey(TOTAL_SCORE_KEY);
        return userDbCounter.getInt(userId, key);
    }

    static void incrTotalScore(long userId, int increment) {
        Counter userDbCounter = CounterProvider.instance().getUserDbCounter();
        String key = CounterKeys.USER_MARK.buildKey(TOTAL_SCORE_KEY);
        userDbCounter.incr(userId, key, increment);
    }

    static int getLoginDays(long userId) {
        Counter userDbCounter = CounterProvider.instance().getUserDbCounter();
        String key = CounterKeys.USER_MARK.buildKey(LOGIN_DAYS_KEY);
        return userDbCounter.getInt(userId, key);
    }

    static long incrLoginDays(long userId) {
        Counter userDbCounter = CounterProvider.instance().getUserDbCounter();
        String key = CounterKeys.USER_MARK.buildKey(LOGIN_DAYS_KEY);
        return userDbCounter.incr(userId, key, 1);
    }

    public static void incDailyLoginCount(long userId, long dateBeginTimeMs) {
        Counter userDbCounter = CounterProvider.instance().getUserDbCounter();
        String key = CounterKeys.USER_MARK.buildKey(DAILY_LOGIN_COUNT, Dates.formatYMD(new Date(dateBeginTimeMs)));
        userDbCounter.incrAndExpireAtTimestamp(userId, key, 1L,
                dateBeginTimeMs + TimeUnit.DAYS.toMillis(1L));
    }

    public static int getDailyLoginCount(long userId, long dateBeginTimeMs) {
        Counter userDbCounter = CounterProvider.instance().getUserDbCounter();
        String key = CounterKeys.USER_MARK.buildKey(DAILY_LOGIN_COUNT, Dates.formatYMD(new Date(dateBeginTimeMs)));
        return userDbCounter.getInt(userId, key);
    }

}
