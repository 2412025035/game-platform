package com.zyd.game.gameserver.user.addiction;

import com.zyd.game.gameserver.user.*;

import com.zyd.game.gameserver.constant.TimeScope;
import com.zyd.game.gameserver.counter.CounterProvider;
import com.zyd.game.misc.key.CounterKeys;

/**
 * <b>防沉迷的计数器读写</b>（内部实现，包内可见）：三份额度都放在计数器里，<b>不是 DB 表</b>。
 *
 * <table>
 *   <tr><th>键</th><th>维度</th><th>库</th><th>过期</th></tr>
 *   <tr><td>{@code dot}</td><td>按 {@code idCard}</td><td>配置库</td><td>次日 0 点</td></tr>
 *   <tr><td>{@code aet}</td><td>按 {@code accountId}</td><td>账号库</td><td>不过期</td></tr>
 *   <tr><td>{@code fet}</td><td>按 {@code facilityId}</td><td>配置库</td><td>不过期</td></tr>
 * </table>
 *
 * <p><b>为什么当日时长用 {@code idCard} 作键而不是 userId</b>：同一个身份证下的多个账号要共用
 * 当日额度，按 userId 记会让「换小号」绕开限制。改键之前先确认这条产品口径没变。
 *
 * <p><b>并发</b>：全部走 {@code CounterProvider}（线程安全，Redis/内存实现由它决定）；
 * 当日键用 {@code incrAndExpireAtTimestamp} 带上「次日 0 点」的过期时间，所以<b>不需要</b>额外的清理作业。
 *
 * <p><b>边界</b>：这里只有「加减与读取」，没有任何判定规则（规则在 {@link UserAddictionChecker}）。
 * 读不到键时返回 {@code 0}，不要把它当成「查不到 = 无限制」——调用方按 0 算剩余时长，结果是<b>立刻踢</b>。
 */
class UserAddictionDAO {

    public static final UserAddictionDAO instance = new UserAddictionDAO();

    private static final String DAILY_ONLINE_TIME_MS = "dot";
    private static final String ACCOUNT_EXPR_TIME_MS = "aet";
    private static final String FACILITY_EXPR_TIME_MS = "fet";

    public void incTodayOnlineTimeMs(String idCard, long incTimeMs) {
        long expireAtTimeMs = TimeScope.EVERY_DAY_AM_0.getTimestamp();
        String key = CounterKeys.ADDICTION.buildKey(DAILY_ONLINE_TIME_MS, idCard);
        CounterProvider.instance().getConfigDbCounter().incrAndExpireAtTimestamp(0L, key, incTimeMs, expireAtTimeMs);
    }

    public long getTodayOnlineTimeMs(String idCard) {
        String key = CounterKeys.ADDICTION.buildKey(DAILY_ONLINE_TIME_MS, idCard);
        return CounterProvider.instance().getConfigDbCounter().getLong(0L, key);
    }

    public void incAccountExprTimeMs(long accountId, long incTimeMs) {
        String key = CounterKeys.ADDICTION.buildKey(ACCOUNT_EXPR_TIME_MS);
        CounterProvider.instance().getAccountDbCounter().incr(accountId, key, incTimeMs);
    }

    public long getAccountExprTimeMs(long accountId) {
        String key = CounterKeys.ADDICTION.buildKey(ACCOUNT_EXPR_TIME_MS);
        return CounterProvider.instance().getAccountDbCounter().getLong(accountId, key);
    }

    public void incrFacilityExprTimeMs(String facilityId, long incTimeMs) {
        String key = CounterKeys.ADDICTION.buildKey(FACILITY_EXPR_TIME_MS, facilityId);
        CounterProvider.instance().getConfigDbCounter().incr(0L, key, incTimeMs);
    }

    public long getFacilityExprTimeMs(String facilityId) {
        String key = CounterKeys.ADDICTION.buildKey(FACILITY_EXPR_TIME_MS, facilityId);
        return CounterProvider.instance().getConfigDbCounter().getLong(0L, key);
    }

}
