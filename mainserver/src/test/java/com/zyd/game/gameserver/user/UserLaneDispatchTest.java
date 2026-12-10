package com.zyd.game.gameserver.user;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.Test;

import com.zyd.game.engine.api.SessionRequestExecutor;
import com.zyd.game.gameserver.constant.ResultConst;

/**
 * {@link UserLaneDispatch} 的契约：<b>只入队、不直跑</b>；投递被拒时返回失败码而不是抛。
 *
 * <p><b>为什么这两条值得测</b>：
 * <ul>
 *   <li>「直跑」看起来更简单，但它会把这个任务插到同一会话正在执行的消息处理中间 ——
 *       而任务改的正是同一个 {@code User} 的状态，于是「偶发数据错乱」取代了一条调度异常；</li>
 *   <li>「被拒时抛」会让调用方（{@code runIfOnline}）拿不到失败码，只能走异常路径，
 *       而它是每分钟的调度线程 —— 一次满邮箱会变成一条堵死的调度线程。</li>
 * </ul>
 */
public class UserLaneDispatchTest {

    private static final int SESSION_ID_KEY = 4242;

    private static final Long USER_ID = 9527L;

    @Test
    public void shouldSubmitInsteadOfRunningInline() {
        RecordingLane lane = new RecordingLane();
        AtomicBoolean ran = new AtomicBoolean();

        ResultConst result = UserLaneDispatch.post(lane, SESSION_ID_KEY, USER_ID, () -> ran.set(true));

        assertTrue("成功时返回 SUCCESS（已入队）", result.isSuccess());
        assertFalse("不能直跑：会破坏同会话 FIFO", ran.get());
        assertEquals("必须投到目标会话的 lane", List.of(SESSION_ID_KEY), lane.keys);
        lane.runAll();
        assertTrue("入队的任务在 lane 上执行", ran.get());
    }

    @Test
    public void shouldReturnAFailureCodeWhenTheMailboxRejects() {
        RecordingLane lane = new RecordingLane();
        lane.failure = new RejectedExecutionException("邮箱满");

        ResultConst result = UserLaneDispatch.post(lane, SESSION_ID_KEY, USER_ID, () -> {
            throw new AssertionError("被拒的任务不该被执行");
        });

        assertFalse("被拒时要返回失败码（调用方据此走「用户不在线」分支）", result.isSuccess());
        assertEquals("失败码固定为 EXCEPTION（出现异常）", ResultConst.EXCEPTION.getId(), result.getId());
    }

    /** 只记录提交；可选地在提交时抛异常（模拟邮箱满 / runtime 已关闭）。 */
    private static final class RecordingLane implements SessionRequestExecutor {

        private final List<Integer> keys = new ArrayList<>();

        private final List<Runnable> tasks = new ArrayList<>();

        private RuntimeException failure;

        @Override
        public void submit(int sessionIdKey, Runnable task) {
            if (failure != null) {
                throw failure;
            }
            keys.add(sessionIdKey);
            tasks.add(task);
        }

        private void runAll() {
            tasks.forEach(Runnable::run);
        }
    }
}
