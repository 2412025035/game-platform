package com.zyd.game.gameserver.user.record;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link UserOnlineSaveRetryQueue} 的<b>有界</b>语义：进队 → 顺带重试 → 最多 {@value
 * UserOnlineSaveRetryQueue#MAX_ATTEMPTS} 次 → 丢弃并留痕；队列有上限；同一用户覆盖不增长。
 *
 * <p><b>为什么这几条值得测</b>：重试最容易写成「无限重试」或「失败就静默丢」——
 * 前者在数据库长期不可用时会拖慢每次注销，后者让数据消失得毫无痕迹。
 * 这三条上限（次数 / 容量 / 时机）就是「不要过度尝试」的全部内容，缺一条这条设计就退化成另一种极端。
 *
 * <p>用假 writer 而不是真库：要验的是<b>队列策略</b>，不是 SQL；真库路径由
 * {@code JdbcWarZoneStore} 那批用例与探针覆盖。
 */
public class UserOnlineSaveRetryQueueTest {

    private static final long USER_ID = 9527L;

    private static final long ACCOUNT_ID = 521L;

    @Before
    public void resetQueue() {
        UserOnlineSaveRetryQueue.resetForTest();
    }

    @After
    public void clearQueue() {
        UserOnlineSaveRetryQueue.resetForTest();
    }

    @Test
    public void shouldRetryOnceAndClearTheQueue() {
        UserOnlineSaveRetryQueue.submit(USER_ID, ACCOUNT_ID, rows(30), new IllegalStateException("连接池抖动"));
        RecordingWriter writer = new RecordingWriter();

        int remaining = UserOnlineSaveRetryQueue.retryPending(writer);

        assertEquals("补写成功后队列必须清空", 0, remaining);
        assertEquals("只该写一次", 1, writer.calls.size());
        assertEquals("要带 userId", USER_ID, writer.calls.get(0).userId);
        assertEquals("要带 accountId（账号维度那张表也要补）", ACCOUNT_ID, writer.calls.get(0).accountId);
        assertEquals("行数要原样带过去", 30, writer.calls.get(0).rows.get(0).onlineSeconds);
        assertEquals(1L, UserOnlineSaveRetryQueue.recoveredCount());
    }

    @Test
    public void shouldGiveUpAfterTheConfiguredAttempts() {
        UserOnlineSaveRetryQueue.submit(USER_ID, ACCOUNT_ID, rows(10), new IllegalStateException("库挂了"));
        RecordingWriter alwaysFails = new RecordingWriter();
        alwaysFails.failure = new IllegalStateException("库还是挂");

        // 提交时算第 1 次；之后每次 retryPending 各算一次，总共最多 MAX_ATTEMPTS 次。
        int remaining = 0;
        for (int i = 0; i < UserOnlineSaveRetryQueue.MAX_ATTEMPTS + 2; i++) {
            remaining = UserOnlineSaveRetryQueue.retryPending(alwaysFails);
        }

        assertEquals("放弃之后队列必须为空（不能永远留着）", 0, remaining);
        // 提交时那次写已经失败过（算第 1 次尝试），所以队列里只会再试 MAX_ATTEMPTS - 1 次。
        assertEquals("重试次数必须有上限", UserOnlineSaveRetryQueue.MAX_ATTEMPTS - 1, alwaysFails.calls.size());
        assertEquals("丢弃要计数（否则没人知道丢了什么）", 1L, UserOnlineSaveRetryQueue.droppedCount());
    }

    @Test
    public void shouldOverwriteTheSameUserInsteadOfGrowing() {
        UserOnlineSaveRetryQueue.submit(USER_ID, ACCOUNT_ID, rows(10), new IllegalStateException("第一次"));
        UserOnlineSaveRetryQueue.submit(USER_ID, ACCOUNT_ID, rows(70), new IllegalStateException("第二次"));

        assertEquals("同一用户只占一个槽位", 1, UserOnlineSaveRetryQueue.pendingUsers());
        RecordingWriter writer = new RecordingWriter();
        UserOnlineSaveRetryQueue.retryPending(writer);

        assertEquals("写的是后一次（更完整的）快照", 70, writer.calls.get(0).rows.get(0).onlineSeconds);
    }

    @Test
    public void shouldStopAcceptingWhenFull() {
        for (int i = 0; i < UserOnlineSaveRetryQueue.MAX_PENDING_USERS; i++) {
            UserOnlineSaveRetryQueue.submit(1000L + i, ACCOUNT_ID, rows(5), new IllegalStateException("满"));
        }
        int before = UserOnlineSaveRetryQueue.pendingUsers();

        UserOnlineSaveRetryQueue.submit(999_999L, ACCOUNT_ID, rows(5), new IllegalStateException("再来一个"));

        assertEquals("队列有上限：满了就不再接收", UserOnlineSaveRetryQueue.MAX_PENDING_USERS, before);
        assertEquals("新来的被丢弃", UserOnlineSaveRetryQueue.MAX_PENDING_USERS,
                UserOnlineSaveRetryQueue.pendingUsers());
        assertEquals("丢弃要计数", 1L, UserOnlineSaveRetryQueue.droppedCount());
    }

    @Test
    public void shouldDoNothingWhenTheQueueIsEmpty() {
        RecordingWriter writer = new RecordingWriter();

        int remaining = UserOnlineSaveRetryQueue.retryPending(writer);

        assertEquals(0, remaining);
        assertTrue("队列空时不该碰 writer（注销路径上这一步要足够便宜）", writer.calls.isEmpty());
    }

    @Test
    public void shouldSkipTheAccountTableWhenTheAccountIdIsUnknown() {
        UserOnlineSaveRetryQueue.submit(USER_ID, -1L, rows(10), new IllegalStateException("取不到 accountId"));
        RecordingWriter writer = new RecordingWriter();

        UserOnlineSaveRetryQueue.retryPending(writer);

        assertEquals("仍然要补用户维度那张表", 1, writer.calls.size());
        assertEquals(-1L, writer.calls.get(0).accountId);
    }

    @Test
    public void shouldStopTheBatchAtTheFirstFailure() {
        // 库挂时每一次写都要等连接池超时（HikariCP 默认 30s）。所以「失败即停」是及时终止的关键：
        // 20 个在队也只付一次超时，而不是 20 次（或上一版的上限 8 次 = 4 分钟）。
        for (int i = 0; i < 20; i++) {
            UserOnlineSaveRetryQueue.submit(2000L + i, ACCOUNT_ID, rows(5), new IllegalStateException("库挂了"));
        }
        RecordingWriter failing = new RecordingWriter();
        failing.failure = new IllegalStateException("库还挂着");

        int remaining = UserOnlineSaveRetryQueue.retryPending(failing,
                UserOnlineSaveRetryQueue.MAX_RETRIES_PER_SAVE, true);

        assertEquals("第一次失败就该停：只付一次连接超时", 1, failing.calls.size());
        assertEquals("其余仍在队列里（等冷却结束或关服那次）", 20, remaining);
        assertEquals("没到尝试上限，不该有丢弃", 0L, UserOnlineSaveRetryQueue.droppedCount());
    }

    @Test
    public void shouldSkipTheBatchDuringTheCooldown() {
        for (int i = 0; i < 5; i++) {
            UserOnlineSaveRetryQueue.submit(4000L + i, ACCOUNT_ID, rows(5), new IllegalStateException("库挂了"));
        }
        RecordingWriter failing = new RecordingWriter();
        failing.failure = new IllegalStateException("库还挂着");
        UserOnlineSaveRetryQueue.retryPending(failing, 8, true);
        int attemptsBeforeCooldown = failing.calls.size();

        // 冷却窗口内又来一次注销：一次写库都不该做（否则断线高峰会把注销线程全占满）。
        int remaining = UserOnlineSaveRetryQueue.retryPending(failing, 8, true);

        assertEquals("冷却期内不尝试", attemptsBeforeCooldown, failing.calls.size());
        assertEquals("但队列必须还在（数据没丢）", 5, remaining);
    }

    @Test
    public void shouldResumeAfterTheCooldownExpires() {
        UserOnlineSaveRetryQueue.submit(5000L, ACCOUNT_ID, rows(5), new IllegalStateException("库挂了"));
        RecordingWriter failing = new RecordingWriter();
        failing.failure = new IllegalStateException("库还挂着");
        UserOnlineSaveRetryQueue.retryPending(failing, 8, true);
        int afterFailure = failing.calls.size();

        // 用例里不真的等 30 秒：用 resetForTest 把冷却清掉，模拟「冷却到期」。
        // 这条钉的是「冷却不是永久的」——否则库恢复后队列再也不会被推进。
        UserOnlineSaveRetryQueue.resetCooldownForTest();
        RecordingWriter ok = new RecordingWriter();
        UserOnlineSaveRetryQueue.retryPending(ok, 8, true);

        assertEquals("冷却到期后必须重新尝试", afterFailure + 1, failing.calls.size() + ok.calls.size());
        assertEquals("成功后队列清空", 0, UserOnlineSaveRetryQueue.pendingUsers());
    }

    @Test
    public void shouldSweepTheWholeQueueOnShutdownWhenTheDatabaseIsHealthy() {
        for (int i = 0; i < 20; i++) {
            UserOnlineSaveRetryQueue.submit(3000L + i, ACCOUNT_ID, rows(5), new IllegalStateException("库挂了"));
        }
        RecordingWriter writer = new RecordingWriter();

        int remaining = UserOnlineSaveRetryQueue.retryPending(writer);

        assertEquals("关服路径要一次清空", 0, remaining);
        assertEquals(20, writer.calls.size());
    }

    @Test
    public void shutdownSweepShouldAlsoStopAtTheFirstFailure() {
        // 关服也不能被拖住：库挂着时 1024 条 × 30s 会把关闭流程挂成小时级。
        for (int i = 0; i < 20; i++) {
            UserOnlineSaveRetryQueue.submit(6000L + i, ACCOUNT_ID, rows(5), new IllegalStateException("库挂了"));
        }
        RecordingWriter failing = new RecordingWriter();
        failing.failure = new IllegalStateException("库还挂着");

        int remaining = UserOnlineSaveRetryQueue.retryPending(failing);

        assertEquals("关服全量扫也要失败即停", 1, failing.calls.size());
        assertEquals("剩下的会随进程结束一起丢（已在 WARN 里计数）", 20, remaining);
    }

    @Test
    public void shutdownSweepShouldRespectItsDeadline() {
        // 库健康但队列很长时，逐条补写累计也能把关闭拖到几十秒；关服要尽快结束。
        for (int i = 0; i < 50; i++) {
            UserOnlineSaveRetryQueue.submit(7000L + i, ACCOUNT_ID, rows(5), new IllegalStateException("库挂了"));
        }
        RecordingWriter slow = new RecordingWriter();
        slow.delayMs = 20L;   // 每条 20ms：50 条要 1s，预算 100ms 内只该做几条第

        UserOnlineSaveRetryQueue.retryPending(slow, Integer.MAX_VALUE, false, 100L);

        assertTrue("预算内只该补一小部分，实际补了 " + slow.calls.size() + " 条", slow.calls.size() < 50);
        assertTrue("队列里其余必须还在（不是丢了）", UserOnlineSaveRetryQueue.pendingUsers() > 0);
    }

    private static List<UserOnlineRecordDAO.OnlineRecord> rows(int onlineSeconds) {
        List<UserOnlineRecordDAO.OnlineRecord> rows = new ArrayList<>();
        rows.add(new UserOnlineRecordDAO.OnlineRecord(new Date(1_700_000_000_000L), onlineSeconds));
        return rows;
    }

    /** 假 writer：记录调用；可选地在调用时抛异常或故意变慢。 */
    private static final class RecordingWriter implements UserOnlineSaveRetryQueue.Writer {

        private final List<Call> calls = new ArrayList<>();

        private RuntimeException failure;

        /** 每条模拟的写库耗时（用例用它验证「关服预算」）。 */
        private long delayMs;

        @Override
        public void write(long userId, long accountId, List<UserOnlineRecordDAO.OnlineRecord> rows) {
            calls.add(new Call(userId, accountId, rows));
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    private record Call(long userId, long accountId, List<UserOnlineRecordDAO.OnlineRecord> rows) {
    }
}
