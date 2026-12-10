package com.zyd.game.gameserver.user.cache;

import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 测试登录（{@code 0_0} 后门）里「账号 / 用户解析」的单飞缓存。
 *
 * <p><b>它修的是什么</b>：{@code UserLoginParam4Test.preprocess} 原本是 check-then-act ——
 * 先查 {@code Channel2Account0}，再查计数器 {@code CounterKeys.TEST_ACCOUNT}，两者都没有才
 * 用 ID 生成器建号并回写计数。三步之间没有任何互斥，所以<b>同一账号的 N 条连接同时登录会各建一个账号</b>。
 * 实测（2026-10-29，并发探针）：3 线程 → 3 个 userId、4 线程 → 4 个 userId，每次复现。
 *
 * <p><b>为什么用「单飞缓存」而不是加锁</b>：加锁只能保证「同一时刻只有一个线程在建号」，
 * 后一个线程仍然要去<b>读</b>前一个线程写下的结果，而这两处读（{@code Channel2Account0} 与计数器）
 * 都不是主库读 —— 读不到新值就照样建第二个账号，缺陷会以「概率降低」的形式留下来。
 * {@link ConcurrentHashMap#computeIfAbsent} 的语义是「同一个 key 的映射函数至多执行一次」，
 * 所以后续线程拿到的就是第一次建出来的 id，不依赖任何读的时效性。
 *
 * <p><b>与持久层的关系</b>：本类是<b>进程内</b>的一层前置缓存，命中不到时仍然走原来的持久路径
 * （先查 {@code Channel2Account0}、再查计数器、最后才建号），所以：
 * <ul>
 *   <li>跨进程一致：别的进程建过的账号，本进程第一次解析时会从持久层读到；</li>
 *   <li>重启后一致：缓存是空的，第一次解析回到持久路径。</li>
 * </ul>
 *
 * <p><b>并发约定</b>：两个 map 都是 {@link ConcurrentHashMap}，无锁；映射函数里会做 DB 调用
 * （建号、查 userId），期间只阻塞哈希到同一个桶的 key。这是测试后门，调用频率低，可以接受。
 * 映射函数返回 {@code null} 时不会写入缓存（下一次调用会重试），这是有意的：
 * 「查不到」不能被缓存成永久结论。
 *
 * <p><b>失效条件</b>：缓存一旦写入就不再失效。若在<b>同一个进程</b>里删掉了库里的账号/用户行
 * （测试清理），后续登录仍会返回旧 id —— 这时调用 {@link #clear()}，或重启进程。
 * 正常登录（{@code 0_1}）不经过本类。
 *
 * <p>包内可见：使用者只有 {@code UserLoginParam4Test} 与它的用例。
 */
public final class TestAccountResolveCache {

    /** 账号名 → accountId。 */
    private static final ConcurrentHashMap<String, Long> ACCOUNT_IDS = new ConcurrentHashMap<String, Long>();

    /** {@code accountId@zoneId} → userId。按账号 id 而不是账号名做 key：清理重建后账号名可能对应新 id。 */
    private static final ConcurrentHashMap<String, Long> USER_IDS = new ConcurrentHashMap<String, Long>();

    private TestAccountResolveCache() {
    }

    /**
     * 解析账号 id：命中缓存直接返回，否则调用 {@code persistentResolver} 并在成功后缓存。
     *
     * @param account            账号名（{@code 0_0} 请求里的 {@code account} 字段）
     * @param persistentResolver 真正的「查或建」逻辑；<b>必须可重入无副作用地重试</b>（返回 null 时下次还会调）
     * @return 账号 id；{@code null} 表示解析失败（不会写入缓存）
     */
    public static Long resolveAccountId(String account, Supplier<Long> persistentResolver) {
        if (account == null) {
            return persistentResolver.get();
        }
        return ACCOUNT_IDS.computeIfAbsent(account, key -> persistentResolver.get());
    }

    /**
     * 解析 userId：同一账号在同一区服只解析一次。
     *
     * @param accountId          账号 id（先由 {@link #resolveAccountId} 得到）
     * @param zoneId             区服 id（合服时同一个账号在不同区服是不同的 userId）
     * @param persistentResolver 真正的「查或建」逻辑
     */
    public static Long resolveUserId(long accountId, int zoneId, Supplier<Long> persistentResolver) {
        return USER_IDS.computeIfAbsent(accountId + "@" + zoneId, key -> persistentResolver.get());
    }

    /** 清空两个缓存（用例用；生产不需要）。 */
    public static void clear() {
        ACCOUNT_IDS.clear();
        USER_IDS.clear();
    }

    public static int cachedAccountCount() {
        return ACCOUNT_IDS.size();
    }

    public static int cachedUserCount() {
        return USER_IDS.size();
    }
}
