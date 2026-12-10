package com.zyd.game.gameserver.user.record;

import com.zyd.game.gameserver.log.MainLogger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>日在线秒数写库失败后的有界重试队列</b>：进队一次，最多再试两次，然后如实丢弃并留痕。
 *
 * <p><b>为什么要有它</b>（2026-11-10）：`UserOnlineRecord.save()` 失败后，{@code UserOnlineRecord}
 * 对象随即被从用户属性里摘掉，异常一过就没有第二次机会 —— 当天那段在线时长直接丢。
 * 一次瞬时故障（连接池抖动 / 死锁被回滚）不值得丢数据，但也不值得为它造一套持久化队列。
 *
 * <p><b>「不要过度尝试」落在三处硬上限</b>：
 * <ul>
 *   <li><b>每条最多 {@value #MAX_ATTEMPTS} 次</b>（提交时算第 1 次失败，之后最多再试 2 次）；</li>
 *   <li><b>队列最多 {@value #MAX_PENDING_USERS} 个用户</b>，满了就丢新来的（不挤掉已在队列里的）；</li>
 *   <li><b>只在两个时机重试</b>：下一次 {@code save()} 之前（顺带），以及关服排空之后（最后一次）。
 *       没有后台线程、没有定时器 —— 数据库长期不可用时，多试只会把注销路径拖慢。</li>
 * </ul>
 *
 * <p><b>为什么按 userId 覆盖而不是逐条排队</b>：同一用户后来的快照包含更早的累计（{@code calcDayOnlineSeconds}
 * 是累加的），所以「新的覆盖旧的」等价且更省；写入是绝对值 {@code ON DUPLICATE KEY UPDATE}，重复写幂等。
 *
 * <p><b>丢弃必须可见</b>：每次丢弃打一条 WARN，带 userId、行数、已试次数、原因、累计丢弃数。
 * 静默丢数据是这一整类问题最初的样子（当时只有一条 `dispatching event error`，看不出是谁）。
 *
 * <p><b>语义</b>：本队列是<b>尽力而为</b>，不是「不可丢」通道 —— 进程崩溃时队列内容一起丢。
 * 要真正的至少一次，得把队列持久化，那是 T04 第二阶段的活（要先定「队列放哪、崩了怎么办」）。
 *
 * <p><b>并发</b>：{@link ConcurrentHashMap} 的原子操作，无锁（本模块禁用 {@code synchronized}）。
 * 重试可能被多个注销线程同时触发；同一用户被两个线程同时重试时，{@code replace} 会让只有一方成功
 * —— 另一方什么也不做（写入本身幂等，所以「多写一次」也无害）。
 */
public final class UserOnlineSaveRetryQueue {

    /** 队列里最多保留多少个用户；满了丢新来的。 */
    static final int MAX_PENDING_USERS = 1024;

    /** 每条最多尝试次数（提交算第 1 次）。 */
    static final int MAX_ATTEMPTS = 3;

    /**
     * <b>每次 {@code save()} 顺带重试最多这么多个用户</b>（成功时才会用到这个上限）。
     *
     * <p><b>为什么需要上限</b>（2026-11-10 自查）：{@code save()} 发生在<b>注销线程</b>上。
     * 队列里攒了 1024 个用户时，一次注销串行尝试 1024 次写库会把这个玩家的断线处理拖住，
     * 而这与他本人的保存毫无关系。
     *
     * <p><b>但光有数量上限不够</b>：库挂了时<b>每一次</b>写都要等连接池超时
     * （外部的 {@code dbconnector} 用 HikariCP，默认 {@code connectionTimeout=30s}），
     * 8 次就是 4 分钟。所以真正能及时终止的是 {@link #FAILURE_COOLDOWN_MS} + 「第一次失败就停」。
     */
    static final int MAX_RETRIES_PER_SAVE = 8;

    /**
     * <b>一次重试失败后的冷却窗口</b>：窗口内不再做任何顺带重试。
     *
     * <p><b>为什么必须有它</b>：没有冷却的话，库挂着时<b>每一个</b>玩家断线都要先付一次
     * 连接超时（30s）—— 断线高峰会把注销线程全占满，而重试本身注定失败。
     * 冷却期间那些用户就留在队列里等关服那一次（或库恢复后的第一次注销）。
     *
     * <p>取 30s 的理由：与连接池的单次超时同量级 —— 库刚恢复时最迟半分钟就能重新尝试，
     * 而库没恢复时这半分钟内一个玩家都不会被拖慢。
     */
    static final long FAILURE_COOLDOWN_MS = 30_000L;

    /**
     * <b>关服补写的总时长预算</b>。
     *
     * <p>库健康但队列里有上千条时，逐条补写累计也能把关闭拖到几十秒；关服的首要要求是尽快结束。
     * 没补上的在日志里计数（进程结束后就没了）—— 它们本来就是之前失败的数据。
     * 注意它只在两次写之间检查：单次写库不可打断，所以「库不可用」那种情况靠「第一次失败就停」。
     */
    public static final long SHUTDOWN_RETRY_DEADLINE_MS = 2_000L;

    /** 真正写库的动作；抽出来是为了让用例能给假 writer，不必连库。 */
    interface Writer {
        void write(long userId, long accountId, List<UserOnlineRecordDAO.OnlineRecord> rows) throws Exception;
    }

    /** 生产用的 writer：两张表都要写（用户维度 + 账号维度）。 */
    private static final Writer DAO_WRITER = (userId, accountId, rows) -> {
        UserOnlineRecordDAO.insertOrUpdateUserOnlineRecord(userId, rows);
        if (accountId > 0) {
            AccountOnlineRecordDAO.insertOrUpdateOnlineSeconds(accountId, userId, rows);
        }
    };

    private static final Map<Long, Pending> PENDING = new ConcurrentHashMap<>();

    /** 冷却截止时刻（毫秒）。{@code 0} = 不冷却。 */
    private static final AtomicLong NEXT_RETRY_AT_MS = new AtomicLong();

    private static final AtomicLong DROPPED = new AtomicLong();

    private static final AtomicLong RECOVERED = new AtomicLong();

    private UserOnlineSaveRetryQueue() {
    }

    /**
     * 记录一次失败，进队等重试。
     *
     * @param userId   用户
     * @param accountId 账号；{@code <=0} 表示拿不到（那时只重试用户维度那张表）
     * @param rows     这次本来要写的行（跨天时是多行）
     * @param cause    失败原因（进日志用）
     */
    static void submit(long userId, long accountId, List<UserOnlineRecordDAO.OnlineRecord> rows, Throwable cause) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        List<UserOnlineRecordDAO.OnlineRecord> snapshot = new ArrayList<>(rows);
        Pending previous = PENDING.get(userId);
        if (previous == null && PENDING.size() >= MAX_PENDING_USERS) {
            long dropped = DROPPED.incrementAndGet();
            MainLogger.defaultLog.warn("<UserOnlineSaveRetryQueue> 队列已满（{} 个用户），不再接收："
                    + "userId={} rows={} 原因={}（累计丢弃 {} 次）", MAX_PENDING_USERS, userId, snapshot.size(),
                    describe(cause), dropped);
            return;
        }
        int attempts = previous == null ? 1 : previous.attempts + 1;
        PENDING.put(userId, new Pending(accountId, snapshot, attempts, cause));
    }

    /**
     * 顺带重试一小批（注销路径上调用）。<b>冷却期内直接返回</b>，一次写库都不做。
     *
     * <p>失败不抛：调用方是注销路径，重试失败不该影响它。
     */
    static void retryPending() {
        retryPending(DAO_WRITER, MAX_RETRIES_PER_SAVE, true);
    }

    /** 全量重试（关服路径；忽略冷却，但仍然「第一次失败就停」）。失败不抛。 */
    public static void retryPendingAll() {
        retryPending(DAO_WRITER, Integer.MAX_VALUE, false, Long.MAX_VALUE);
    }

    /**
     * 全量重试，且<b>总时长不超过 {@code deadlineMs}</b>（关服路径用）。
     *
     * <p><b>为什么关服也要有预算</b>：库健康但队列里有上千条时，一条一条补写虽然每次只有几毫秒，
     * 累计也能把关闭拖到几十秒 —— 而关服的首要要求是<b>尽快结束</b>。
     * 没补上的那些会在日志里计数（进程结束后就没了），这是可接受的：它们本来就是之前失败的数据。
     *
     * <p><b>预算挡不住什么</b>：单次写库本身不可打断（它可能卡在连接池超时上）。
     * 所以「库不可用」那种情况靠的是「第一次失败就停」，不是这个预算。
     */
    public static void retryPendingAll(long deadlineMs) {
        retryPending(DAO_WRITER, Integer.MAX_VALUE, false, deadlineMs);
    }

    /** 全量重试一次（用例与关服路径）。 */
    static int retryPending(Writer writer) {
        return retryPending(writer, Integer.MAX_VALUE, false, Long.MAX_VALUE);
    }

    /**
     * 重试至多 {@code maxEntries} 个用户。
     *
     * <p><b>「第一次失败就停」</b>：一次写失败已经说明库不可用，再试只是把阻塞时间乘上剩余条数。
     * 剩下的留在队列里（关服那次还会再试一次）。
     *
     * @param honorCooldown {@code true} = 冷却期内直接返回（注销路径）；{@code false} = 忽略冷却（关服）
     * @return 仍然失败（含被丢弃）的用户数；{@code 0} 表示队列已清空
     */
    static int retryPending(Writer writer, int maxEntries, boolean honorCooldown) {
        return retryPending(writer, maxEntries, honorCooldown, Long.MAX_VALUE);
    }

    /**
     * 同 {@link #retryPending(Writer, int, boolean)}，但整批不超过 {@code deadlineMs}。
     *
     * <p>预算只在<b>两次写之间</b>检查：单次写库不可打断（可能卡在连接池超时上）。
     */
    static int retryPending(Writer writer, int maxEntries, boolean honorCooldown, long deadlineMs) {
        if (PENDING.isEmpty() || maxEntries <= 0) {
            return PENDING.size();
        }
        if (honorCooldown && System.currentTimeMillis() < NEXT_RETRY_AT_MS.get()) {
            return PENDING.size();
        }
        long stopAt = deadlineMs == Long.MAX_VALUE ? Long.MAX_VALUE : System.currentTimeMillis() + deadlineMs;
        int attempted = 0;
        for (Map.Entry<Long, Pending> entry : new ArrayList<>(PENDING.entrySet())) {
            if (attempted >= maxEntries || System.currentTimeMillis() >= stopAt) {
                break;
            }
            attempted++;
            if (!retryOne(writer, entry.getKey(), entry.getValue())) {
                // 失败 = 库不可用：停止本批，并进入冷却（避免下一个注销再付一次超时）。
                NEXT_RETRY_AT_MS.set(System.currentTimeMillis() + FAILURE_COOLDOWN_MS);
                break;
            }
        }
        return PENDING.size();
    }

    /**
     * 重试一个用户。
     *
     * @return {@code true} = 写成功（或该条已被丢弃）；{@code false} = 这次写失败（调用方应停止本批）
     */
    private static boolean retryOne(Writer writer, long userId, Pending pending) {
        if (pending.attempts >= MAX_ATTEMPTS) {
            drop(userId, pending, "已达最大尝试次数");
            return true;
        }
        try {
            writer.write(userId, pending.accountId, pending.rows);
            if (PENDING.remove(userId, pending)) {
                RECOVERED.incrementAndGet();
                MainLogger.defaultLog.info("<UserOnlineSaveRetryQueue> 补写成功：userId={} rows={} 第 {} 次尝试",
                        userId, pending.rows.size(), pending.attempts + 1);
            }
            return true;
        } catch (Throwable t) {
            Pending next = new Pending(pending.accountId, pending.rows, pending.attempts + 1, t);
            // 只在「队列里还是这一份」时替换：期间有新快照进来就以新的为准（更新的数据更完整）。
            if (PENDING.replace(userId, pending, next) && next.attempts >= MAX_ATTEMPTS) {
                drop(userId, next, "已达最大尝试次数");
            }
            return false;
        }
    }

    private static void drop(long userId, Pending pending, String why) {
        if (!PENDING.remove(userId, pending)) {
            return;
        }
        long dropped = DROPPED.incrementAndGet();
        MainLogger.defaultLog.warn("<UserOnlineSaveRetryQueue> 放弃补写（{}）：userId={} rows={} 已尝试 {} 次 "
                + "原因={}（累计丢弃 {} 次；这一段日在线秒数就此丢失）", why, userId, pending.rows.size(),
                pending.attempts, describe(pending.cause), dropped);
    }

    private static String describe(Throwable cause) {
        return cause == null ? "unknown" : cause.getClass().getSimpleName() + ": " + cause.getMessage();
    }

    /** 队列里还有多少个用户（诊断 / 关服日志用）。 */
    public static int pendingUsers() {
        return PENDING.size();
    }

    /** 累计成功补写的用户次数（诊断用）。 */
    static long recoveredCount() {
        return RECOVERED.get();
    }

    /** 累计丢弃的用户次数（诊断用）。 */
    static long droppedCount() {
        return DROPPED.get();
    }

    /** 只给用例：清空队列与计数，避免用例之间互相污染。 */
    static void resetForTest() {
        PENDING.clear();
        DROPPED.set(0);
        RECOVERED.set(0);
        NEXT_RETRY_AT_MS.set(0L);
    }

    /** 只给用例：清掉冷却（模拟「冷却到期」），不真的等 30 秒。 */
    static void resetCooldownForTest() {
        NEXT_RETRY_AT_MS.set(0L);
    }

    private static final class Pending {

        private final long accountId;

        private final List<UserOnlineRecordDAO.OnlineRecord> rows;

        private final int attempts;

        private final Throwable cause;

        private Pending(long accountId, List<UserOnlineRecordDAO.OnlineRecord> rows, int attempts, Throwable cause) {
            this.accountId = accountId;
            this.rows = rows;
            this.attempts = attempts;
            this.cause = cause;
        }
    }
}
