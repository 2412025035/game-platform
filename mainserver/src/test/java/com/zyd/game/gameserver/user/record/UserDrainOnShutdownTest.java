package com.zyd.game.gameserver.user.record;

import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserImpl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

/**
 * 关服排空的判定：谁被保存了、谁失败了、超时之后谁没被处理。
 *
 * <h2>为什么值得单独测</h2>
 * 排空是「尽量少丢数据」的最后一道工序，它出错的方式都很安静：
 * <ul>
 *   <li>某个用户保存抛异常 → 若实现里没 catch，整批排空中断，后面的人全丢；</li>
 *   <li>超时后继续硬刷 → 关服被拖死，运维只能 kill -9，结果丢得更多；</li>
 *   <li>超时后把「未处理」算成「已处理」→ 日志看起来干净，实际丢了数据。</li>
 * </ul>
 * 三种都不会让进程崩，所以只能靠断言钉住。
 *
 * <h2>为什么不需要引擎</h2>
 * 只依赖 {@link UserImpl}（构造只需 userId）与一个假的 {@code UserFlusher}。
 */
public class UserDrainOnShutdownTest {

    private static UserImpl user(long id) {
        return new UserImpl(id);
    }

    @Test
    public void emptyOnlineListIsNotAnError() {
        UserDrainOnShutdown.Result result = UserDrainOnShutdown.drain(
                Collections.<UserImpl>emptyList(), user -> { }, 1000L);
        assertEquals(0, result.total);
        assertEquals(0, result.flushed);
        assertFalse(result.timedOut);
        assertTrue(result.notFlushedUserIds.isEmpty());
    }

    @Test
    public void flushesEveryOnlineUser() {
        List<UserImpl> users = Arrays.asList(user(1L), user(2L), user(3L));
        List<Long> flushed = new ArrayList<Long>();
        UserDrainOnShutdown.Result result = UserDrainOnShutdown.drain(users, u -> flushed.add(u.getIdKey()), 1000L);

        assertEquals(3, result.total);
        assertEquals(3, result.flushed);
        assertEquals(0, result.failed);
        assertFalse(result.timedOut);
        assertEquals("每个在线用户都要被保存一次，且顺序与入参一致",
                Arrays.asList(1L, 2L, 3L), flushed);
    }

    @Test
    public void singleFailureDoesNotStopTheRest() {
        List<UserImpl> users = Arrays.asList(user(1L), user(2L), user(3L));
        List<Long> flushed = new ArrayList<Long>();
        UserDrainOnShutdown.Result result = UserDrainOnShutdown.drain(users, u -> {
            if (u.getIdKey() == 2L) {
                throw new IllegalStateException("模拟保存失败");
            }
            flushed.add(u.getIdKey());
        }, 1000L);

        assertEquals(3, result.total);
        assertEquals(2, result.flushed);
        assertEquals(1, result.failed);
        assertFalse(result.timedOut);
        assertEquals("失败的那个不阻断后面的用户", Arrays.asList(1L, 3L), flushed);
    }

    @Test
    public void timeoutStopsStartingNewFlushesAndReportsRemaining() throws Exception {
        List<UserImpl> users = Arrays.asList(user(1L), user(2L), user(3L));
        AtomicInteger flushed = new AtomicInteger();
        // 第一次保存就把预算耗光（预算 20ms，保存 60ms）
        UserDrainOnShutdown.Result result = UserDrainOnShutdown.drain(users, u -> {
            flushed.incrementAndGet();
            Thread.sleep(60L);
        }, 20L);

        assertEquals(3, result.total);
        assertEquals("只有第一个被保存", 1, result.flushed);
        assertTrue("超时必须被标记出来（否则日志看起来是干净的）", result.timedOut);
        assertEquals("未处理的必须逐个列出，便于事后补偿",
                Arrays.asList(2L, 3L), result.notFlushedUserIds);
    }

    @Test
    public void nonPositiveTimeoutMeansUnlimited() throws Exception {
        List<UserImpl> users = Arrays.asList(user(1L), user(2L));
        UserDrainOnShutdown.Result result = UserDrainOnShutdown.drain(users, u -> Thread.sleep(30L), 0L);

        assertEquals("预算 <=0 表示不限制", 2, result.flushed);
        assertFalse(result.timedOut);
    }

    @Test
    public void describeCarriesCountsAndRemainingIds() {
        UserDrainOnShutdown.Result result = UserDrainOnShutdown.drain(
                Arrays.asList(user(7L), user(8L)), u -> {
                    if (u.getIdKey() == 7L) {
                        throw new IllegalStateException("boom");
                    }
                }, 1000L);
        String text = result.describe();
        assertTrue("摘要要带 total：" + text, text.contains("total=2"));
        assertTrue("摘要要带 failed：" + text, text.contains("failed=1"));
        assertTrue("摘要要带 timedOut：" + text, text.contains("timedOut=false"));
    }
}
