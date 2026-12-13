package com.zyd.game.gameserver.user;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Test;

import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.zone.Zone;

/**
 * {@link UserSerialDispatch} 的<b>投递顺序</b>：优先该用户自己的 Actor（按 userId），投不出去才回落。
 *
 * <p><b>为什么这几条值得测</b>：投递通道选错的后果不是「慢」，而是「同一用户被两个执行点并发修改」——
 * 而那种缺陷只在运行期偶发出现，日志里看不出是投递的问题。三条判据：
 * <ul>
 *   <li>有 Actor 时<b>必须走 Actor</b>，且带上的是 <b>userId</b>（不是 sessionIdKey）；</li>
 *   <li>Actor 明确拒绝时才回落（回落是迁移期事实，不是容错）；</li>
 *   <li>一条通道都没有时返回失败码，<b>不直跑、不静默</b>。</li>
 * </ul>
 */
public class UserSerialDispatchTest {

    private static final long USER_ID = 9527L;

    @After
    public void reset() {
        UserSerialDispatch.installForTest(null);
    }

    @Test
    public void shouldPreferTheUserActorAndCarryTheUserId() {
        RecordingActor actor = new RecordingActor();
        UserSerialDispatch.installForTest(actor);
        List<String> ran = new ArrayList<>();

        ResultConst result = UserSerialDispatch.post(USER_ID, () -> ran.add("ran"));

        assertTrue("成功时返回 SUCCESS（已入队）", result.isSuccess());
        assertEquals("必须投到该用户自己的 actor", List.of(USER_ID), actor.userIds);
        assertTrue("不能直跑：直跑会破坏「同一用户串行」", ran.isEmpty());
        actor.runAll();
        assertEquals("入队的工作在 actor 上执行", List.of("ran"), ran);
    }

    @Test
    public void shouldFallBackOnlyWhenTheActorRefuses() {
        RecordingActor refusing = new RecordingActor();
        refusing.accept = false;
        UserSerialDispatch.installForTest(refusing);

        ResultConst result = UserSerialDispatch.post(USER_ID, () -> { });

        assertFalse("actor 拒绝时这一次不算投出", result.isSuccess());
        assertEquals("必须先把 actor 试一次（回落不是默认路径）", 1, refusing.userIds.size());
    }

    @Test
    public void shouldReportFailureInsteadOfRunningInlineWhenNoChannelIsAvailable() {
        RecordingActor refusing = new RecordingActor();
        refusing.accept = false;
        UserSerialDispatch.installForTest(refusing);
        List<String> ran = new ArrayList<>();

        // 测试环境里既没有会话 lane（UserHandler 未安装驱动），也没有 userjob 客户端。
        ResultConst result = UserSerialDispatch.post(USER_ID, () -> ran.add("ran"));

        assertFalse("没有通道时必须返回失败", result.isSuccess());
        assertEquals("绝不能直跑", 0, ran.size());
        assertEquals(ResultConst.EXCEPTION.getId(), result.getId());
    }

    @Test
    public void shouldRejectNullWork() {
        UserSerialDispatch.installForTest(new RecordingActor());

        ResultConst result = UserSerialDispatch.post(USER_ID, null);

        assertEquals(ResultConst.PARAM_ERROR.getId(), result.getId());
    }

    // ========== postIfStillOnline：执行时再确认玩家仍在线 ==========

    @Test
    public void shouldRunTheWorkWithTheUserWhoIsStillOnline() {
        RecordingActor actor = new RecordingActor();
        UserSerialDispatch.installForTest(actor);
        User user = new FakeUser(USER_ID);
        List<Long> ranFor = new ArrayList<>();

        ResultConst result = UserSerialDispatch.postIfStillOnline(USER_ID, id -> user, u -> ranFor.add(u.getId()));

        assertTrue("成功时返回 SUCCESS（已入队）", result.isSuccess());
        assertEquals("投递时不执行", 0, ranFor.size());
        actor.runAll();
        assertEquals("执行时玩家仍在线：对传来的那个玩家执行", List.of(USER_ID), ranFor);
    }

    @Test
    public void shouldDoNothingWhenTheUserLoggedOutBeforeTheWorkRuns() {
        RecordingActor actor = new RecordingActor();
        UserSerialDispatch.installForTest(actor);
        List<String> ran = new ArrayList<>();

        ResultConst result = UserSerialDispatch.postIfStillOnline(USER_ID, id -> null, u -> ran.add("ran"));

        assertTrue(result.isSuccess());
        // 玩家在「投递」与「执行」之间下线：这是正常情况，不是异常。
        actor.runAll();

        assertEquals("已下线就不执行", 0, ran.size());
    }

    @Test
    public void shouldReportFailureWithoutRunningWhenNoChannelIsAvailableForStillOnlineWork() {
        RecordingActor refusing = new RecordingActor();
        refusing.accept = false;
        UserSerialDispatch.installForTest(refusing);
        List<String> ran = new ArrayList<>();

        ResultConst result = UserSerialDispatch.postIfStillOnline(USER_ID, id -> new FakeUser(USER_ID),
                u -> ran.add("ran"));

        assertFalse("没有通道时必须返回失败，由调用点决定怎么办", result.isSuccess());
        assertEquals(ResultConst.EXCEPTION.getId(), result.getId());
        assertEquals("绝不能直跑", 0, ran.size());
    }

    @Test
    public void shouldOnlyLookTheUserUpWhenTheWorkRuns() {
        RecordingActor actor = new RecordingActor();
        UserSerialDispatch.installForTest(actor);
        List<Long> lookedUp = new ArrayList<>();

        UserSerialDispatch.postIfStillOnline(USER_ID, id -> {
            lookedUp.add(id);
            return null;
        }, u -> { });

        assertEquals("投递时不查在线（查了也只是一个随后会变的答案）", 0, lookedUp.size());
        actor.runAll();
        assertEquals(List.of(USER_ID), lookedUp);
    }

    /** 最小 User 实现：只实现身份方法，其余抛 {@link UnsupportedOperationException}。 */
    private static final class FakeUser implements User {

        private final long userId;

        private FakeUser(long userId) {
            this.userId = userId;
        }

        @Override
        public Integer getSessionIdKey() {
            return (int) userId;
        }

        @Override
        public long getRegisterTimeNS() {
            return 1000L;
        }

        @Override
        public String getIP() {
            return "127.0.0.1";
        }

        @Override
        public Long getIdKey() {
            return userId;
        }

        @Override
        public long getId() {
            return userId;
        }

        @Override
        public Zone getZone() {
            throw new UnsupportedOperationException("本用例不使用");
        }

        @Override
        public <T> T getUserPropDirectly(UserPropKey propKey) {
            throw new UnsupportedOperationException("本用例不使用");
        }

        @Override
        public <T> T getUserPropMaybeNull(UserPropKey propKey) {
            throw new UnsupportedOperationException("本用例不使用");
        }

        @Override
        public <T> T putUserProp(UserPropKey propKey, T propValue) {
            throw new UnsupportedOperationException("本用例不使用");
        }

        @Override
        public <T> T deleteUserProp(UserPropKey propKey) {
            throw new UnsupportedOperationException("本用例不使用");
        }

        @Override
        public <T> T getUserPropNotNull(UserPropKey propKey, UserPropBuilder<T> builder) {
            throw new UnsupportedOperationException("本用例不使用");
        }
    }

    /** 假 actor 执行器：记录<b>尝试</b>（无论接受与否）；可配置「拒绝」。 */
    private static final class RecordingActor implements UserSerialExecutor {

        private final List<Long> userIds = new ArrayList<>();

        private final List<Runnable> works = new ArrayList<>();

        private boolean accept = true;

        @Override
        public boolean submit(long userId, Runnable work) {
            // 先记尝试：拒绝时也要能被断言到「我们确实先试了 actor」。
            userIds.add(userId);
            if (!accept) {
                return false;
            }
            works.add(work);
            return true;
        }

        private void runAll() {
            works.forEach(Runnable::run);
        }
    }
}
