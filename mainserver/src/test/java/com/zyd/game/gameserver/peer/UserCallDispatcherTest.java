package com.zyd.game.gameserver.peer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import com.zyd.game.rpc.peer.PeerResult;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;
import com.zyd.game.rpc.usercall.KickOutCodec;
import com.zyd.game.rpc.usercall.KickOutReply;
import com.zyd.game.rpc.usercall.KickOutRequest;

/**
 * {@link UserCallDispatcher} 的结论口径：<b>本地优先、第一个 OK 即目标、没结论 ≠ 不在线</b>。
 *
 * <h2>为什么「没结论」不能当成 USER_OFFLINE</h2>
 * 超时 / 对端拒绝 / 对端抛异常，都说明「我们不知道他有没有被踢」。折成「不在线」会让 GM
 * 认为人没被踢、从而重发 —— 重发本身安全（接收方去重），但结论是错的；更糟的是运维会去别处找人。
 * 所以这类情况必须是 {@code FAILED} 并带上逐台原因。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code catch} 里的 {@code allNotHere = false} 去掉 →
 * {@link #peerFailureIsNotReportedAsOffline()} 与
 * {@link #genericReplyThatIsNeitherDoneNorNotHereIsFailed()} 红（会把「对端没给结论」报成「不在线」）。
 *
 * <p>后半部分用第二个操作（{@link EchoCall}）验证通用调用路径：投递器只认 {@link UserCall} 的描述，
 * 不依赖踢人的类型。
 */
public class UserCallDispatcherTest {

    /** 可编排的本地踢人。 */
    private static final class FakeLocal implements UserCallDispatcher.LocalTarget {

        private boolean online;

        private final List<Long> kicked = new ArrayList<Long>();

        @Override
        public boolean kickOut(long userId, String prompt) {
            if (!online) {
                return false;
            }
            kicked.add(userId);
            return true;
        }
    }

    /** 按「对端 → 结论」编排的假调用器；没编排的对端抛异常（模拟不可达）。 */
    private static final class FakeCaller implements UserCallDispatcher.PeerCaller {

        private final java.util.Map<String, KickOutReply> replies = new java.util.HashMap<>();

        private final List<String> called = new ArrayList<String>();

        private final KickOutCodec codec = new KickOutCodec();

        @Override
        public PeerResult call(String peer, UserCall<?> call, byte[] requestPayload) throws Exception {
            called.add(peer);
            KickOutReply reply = replies.get(peer);
            if (reply == null) {
                throw new IllegalStateException("transport=UNAVAILABLE");
            }
            return PeerResult.of(codec.encodeReply(reply));
        }
    }

    /** 第二个操作（用例专用的「回声」）：用来证明投递器不依赖踢人。 */
    private static final class EchoCall implements UserCall<String> {

        /** 本地是否完成；{@code false} = 本地回「不在这里」。 */
        private boolean localDone;

        private final String requestId;

        private final java.util.List<Long> localTargets = new ArrayList<Long>();

        EchoCall(String requestId) {
            this.requestId = requestId;
        }

        @Override
        public String operation() {
            return "test.echo";
        }

        @Override
        public PeerMethodCodec codec() {
            return ECHO_CODEC;
        }

        @Override
        public String requestId() {
            return requestId;
        }

        @Override
        public Object[] arguments(long userId) {
            return new Object[] {userId};
        }

        @Override
        public String callLocally(long userId) {
            localTargets.add(userId);
            return localDone ? "DONE" : "NOT_HERE";
        }

        @Override
        public boolean completed(String reply) {
            return "DONE".equals(reply);
        }

        @Override
        public boolean userNotHere(String reply) {
            return "NOT_HERE".equals(reply);
        }
    }

    /** 最简编解码：请求是一个 long，应答是一个字符串。 */
    private static final PeerMethodCodec ECHO_CODEC = new PeerMethodCodec() {

        @Override
        public byte[] encodeRequest(Object[] arguments) {
            return java.nio.ByteBuffer.allocate(8).putLong((Long) arguments[0]).array();
        }

        @Override
        public Object[] decodeRequest(byte[] payload) {
            return new Object[] {java.nio.ByteBuffer.wrap(payload).getLong()};
        }

        @Override
        public byte[] encodeReply(Object result) {
            return ((String) result).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }

        @Override
        public Object decodeReply(byte[] payload) {
            return new String(payload, java.nio.charset.StandardCharsets.UTF_8);
        }
    };

    /** 给回声操作用的假调用器：按「对端 → 应答」编排，并记下每台收到的目标玩家。 */
    private static final class EchoCaller implements UserCallDispatcher.PeerCaller {

        private final java.util.Map<String, String> replies = new java.util.HashMap<>();

        private final java.util.Map<String, Long> askedFor = new java.util.HashMap<>();

        @Override
        public PeerResult call(String peer, UserCall<?> call, byte[] requestPayload) throws Exception {
            askedFor.put(peer, (Long) call.codec().decodeRequest(requestPayload)[0]);
            String reply = replies.get(peer);
            if (reply == null) {
                throw new IllegalStateException("transport=UNAVAILABLE");
            }
            return PeerResult.of(call.codec().encodeReply(reply));
        }
    }

    @Test
    public void localHitDoesNotCallPeers() {
        FakeLocal local = new FakeLocal();
        local.online = true;
        FakeCaller caller = new FakeCaller();

        UserCallDispatcher.Outcome outcome = dispatcher(local, List.of("p1:1"), caller)
                .kickOut(1L, "提示", "req-1");

        assertTrue(outcome.kicked());
        assertEquals(UserCallDispatcher.Outcome.OK, outcome.reason());
        assertEquals("本地踢到就不该再问对端（省一次往返，也避免结论分叉）", List.of(), caller.called);
        assertEquals(List.of(1L), local.kicked);
    }

    @Test
    public void localMissThenPeerOk() {
        FakeLocal local = new FakeLocal();
        local.online = false;
        FakeCaller caller = new FakeCaller();
        caller.replies.put("p1:1", KickOutReply.ok());

        UserCallDispatcher.Outcome outcome = dispatcher(local, List.of("p1:1", "p2:2"), caller)
                .kickOut(2L, "提示", "req-2");

        assertTrue(outcome.kicked());
        assertEquals("第一个 OK 就是目标，后面的不必再问", List.of("p1:1"), caller.called);
    }

    @Test
    public void localFailureDoesNotAbortAndPeerCanComplete() {
        FakeCaller caller = new FakeCaller();
        caller.replies.put("p1:1", KickOutReply.ok());
        UserCallDispatcher dispatcher = new UserCallDispatcher((userId, prompt) -> {
            throw new IllegalStateException("redis unavailable");
        }, userId -> List.of("p1:1"), caller);

        UserCallDispatcher.Outcome outcome = dispatcher.kickOut(2L, "提示", "req-local-fail");

        assertTrue(outcome.kicked());
        assertEquals(UserCallDispatcher.Outcome.OK, outcome.reason());
        assertEquals(List.of("p1:1"), caller.called);
    }

    @Test
    public void localFailureWithOnlyOfflinePeersIsFailedNotOffline() {
        FakeCaller caller = new FakeCaller();
        caller.replies.put("p1:1", KickOutReply.userOffline());
        UserCallDispatcher dispatcher = new UserCallDispatcher((userId, prompt) -> {
            throw new IllegalStateException("redis unavailable");
        }, userId -> List.of("p1:1"), caller);

        UserCallDispatcher.Outcome outcome = dispatcher.kickOut(2L, "提示", "req-local-fail");

        assertFalse(outcome.kicked());
        assertEquals(UserCallDispatcher.Outcome.FAILED, outcome.reason());
        assertTrue(outcome.detail().contains("local FAIL"));
    }

    @Test
    public void allCandidatesOfflineReturnsUserOffline() {
        FakeLocal local = new FakeLocal();
        FakeCaller caller = new FakeCaller();
        caller.replies.put("p1:1", KickOutReply.userOffline());
        caller.replies.put("p2:2", KickOutReply.userOffline());

        UserCallDispatcher.Outcome outcome = dispatcher(local, List.of("p1:1", "p2:2"), caller)
                .kickOut(3L, "提示", "req-3");

        assertFalse(outcome.kicked());
        assertEquals("所有候选都明确说不在，才是 USER_OFFLINE", UserCallDispatcher.Outcome.USER_OFFLINE,
                outcome.reason());
    }

    @Test
    public void peerFailureIsNotReportedAsOffline() {
        FakeLocal local = new FakeLocal();
        FakeCaller caller = new FakeCaller();
        caller.replies.put("p1:1", KickOutReply.userOffline());
        // p2:2 没编排 → 抛异常（对端不可达）

        UserCallDispatcher.Outcome outcome = dispatcher(local, List.of("p1:1", "p2:2"), caller)
                .kickOut(4L, "提示", "req-4");

        assertFalse(outcome.kicked());
        assertEquals("对端没给结论不能当成「不在线」", UserCallDispatcher.Outcome.FAILED, outcome.reason());
        assertTrue("失败明细要能定位到是哪一台：" + outcome.detail(), outcome.detail().contains("p2:2"));
    }

    @Test
    public void inProgressDuplicateIsNotReportedAsKicked() {
        FakeLocal local = new FakeLocal();
        FakeCaller caller = new FakeCaller();
        caller.replies.put("p1:1", KickOutReply.duplicate());

        UserCallDispatcher.Outcome outcome = dispatcher(local, List.of("p1:1"), caller)
                .kickOut(5L, "提示", "same-id");

        assertFalse("DUPLICATE = 对方仍在执行、尚未定案，不能报成功", outcome.kicked());
        assertEquals(UserCallDispatcher.Outcome.FAILED, outcome.reason());
        assertTrue("明细要能让运维看出是「还在跑」而不是「不在线」：" + outcome.detail(),
                outcome.detail().contains(KickOutReply.DUPLICATE));
    }

    @Test
    public void replayOfCompletedKickCountsAsKicked() {
        FakeLocal local = new FakeLocal();
        FakeCaller caller = new FakeCaller();
        // 接收方去重表重放的是第一次的结论：成功的重试回 OK，而不是 DUPLICATE。
        caller.replies.put("p1:1", KickOutReply.ok());

        UserCallDispatcher.Outcome outcome = dispatcher(local, List.of("p1:1"), caller)
                .kickOut(5L, "提示", "same-id");

        assertTrue("已完成的重试应报成功（幂等重放）", outcome.kicked());
        assertEquals(UserCallDispatcher.Outcome.OK, outcome.reason());
    }

    @Test
    public void noRouteIsNotReportedAsOffline() {
        FakeLocal local = new FakeLocal();
        FakeCaller caller = new FakeCaller();
        UserCallDispatcher dispatcher = new UserCallDispatcher(local, userId -> {
            throw new UserCallRouter.NoRouteException(ZoneUserCallRouter.REASON_NO_ROUTE,
                    "zoneId=77 没有配对端");
        }, caller);

        UserCallDispatcher.Outcome outcome = dispatcher.kickOut(7L, "提示", "req-7");

        assertFalse(outcome.kicked());
        assertEquals("路由失败不是「不在线」：运维要改配置，不是重发",
                UserCallDispatcher.Outcome.NO_ROUTE, outcome.reason());
        assertTrue("明细要带得出是哪个区没配：" + outcome.detail(), outcome.detail().contains("77"));
        assertEquals("路由解析失败不该去问任何对端", List.of(), caller.called);
    }

    @Test
    public void unexpectedReasonCountsAsFailure() {
        FakeLocal local = new FakeLocal();
        FakeCaller caller = new FakeCaller();
        caller.replies.put("p1:1", new KickOutReply(false, "SOME_CUSTOM_REJECT"));

        UserCallDispatcher.Outcome outcome = dispatcher(local, List.of("p1:1"), caller)
                .kickOut(6L, "提示", "req-6");

        assertFalse(outcome.kicked());
        assertEquals("自定义拒绝不是「不在线」", UserCallDispatcher.Outcome.FAILED, outcome.reason());
        assertTrue(outcome.detail().contains("SOME_CUSTOM_REJECT"));
    }

    // ========== 通用调用：投递器不依赖踢人 ==========

    @Test
    public void genericCallIsCompletedByTheFirstPeerThatAnswersDone() {
        EchoCaller caller = new EchoCaller();
        caller.replies.put("p2:2", "DONE");
        UserCallDispatcher dispatcher = new UserCallDispatcher((userId, prompt) -> false,
                userId -> List.of("p1:1", "p2:2"), caller);
        EchoCall call = new EchoCall("echo-1");

        UserCallDispatcher.Result<String> result = dispatcher.call(9L, call);

        assertTrue(result.isCompleted());
        assertEquals("应答原样交回给调用方", "DONE", result.reply());
        assertEquals("明细写清是哪一台完成的", "p2:2", result.peer());
        assertEquals("本地先问过一次", List.of(9L), call.localTargets);
        assertEquals("发出去的请求带着目标玩家", Long.valueOf(9L), caller.askedFor.get("p2:2"));
    }

    @Test
    public void genericCallIsCompletedLocallyWithoutAskingPeers() {
        EchoCaller caller = new EchoCaller();
        UserCallDispatcher dispatcher = new UserCallDispatcher((userId, prompt) -> false,
                userId -> List.of("p1:1"), caller);
        EchoCall call = new EchoCall("echo-2");
        call.localDone = true;

        UserCallDispatcher.Result<String> result = dispatcher.call(9L, call);

        assertEquals(UserCallDispatcher.Result.Status.COMPLETED, result.status());
        assertEquals(UserCallDispatcher.LOCAL, result.peer());
        assertTrue("本地完成了就不问对端", caller.askedFor.isEmpty());
    }

    @Test
    public void genericCallReportsUserNotHereOnlyWhenEveryCandidateSaysSo() {
        EchoCaller caller = new EchoCaller();
        caller.replies.put("p1:1", "NOT_HERE");
        caller.replies.put("p2:2", "NOT_HERE");
        UserCallDispatcher dispatcher = new UserCallDispatcher((userId, prompt) -> false,
                userId -> List.of("p1:1", "p2:2"), caller);

        UserCallDispatcher.Result<String> result = dispatcher.call(9L, new EchoCall("echo-3"));

        assertEquals(UserCallDispatcher.Result.Status.USER_NOT_HERE, result.status());
    }

    @Test
    public void genericReplyThatIsNeitherDoneNorNotHereIsFailed() {
        EchoCaller caller = new EchoCaller();
        caller.replies.put("p1:1", "RETRY_LATER");
        UserCallDispatcher dispatcher = new UserCallDispatcher((userId, prompt) -> false,
                userId -> List.of("p1:1"), caller);

        UserCallDispatcher.Result<String> result = dispatcher.call(9L, new EchoCall("echo-4"));

        assertEquals("既没完成、也不是「不在我这」：结果未知", UserCallDispatcher.Result.Status.FAILED,
                result.status());
        assertTrue("明细里要带得出对端的应答：" + result.detail(), result.detail().contains("RETRY_LATER"));
    }

    @Test
    public void invalidArgumentsAreRejectedBeforeAnythingRunsLocally() {
        FakeLocal local = new FakeLocal();
        local.online = true;
        UserCallDispatcher dispatcher = new UserCallDispatcher(local, userId -> List.of(), new FakeCaller());
        String tooLongPrompt = "长".repeat(KickOutRequest.MAX_PROMPT_LENGTH + 1);

        try {
            dispatcher.kickOut(1L, tooLongPrompt, "req-invalid");
            fail("非法参数必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("prompt"));
        }
        assertEquals("参数非法时本地也不能先踢（否则对端会因载荷非法而拒绝，两边分叉）",
                List.of(), local.kicked);
    }

    private static UserCallDispatcher dispatcher(FakeLocal local, List<String> peers, FakeCaller caller) {
        return new UserCallDispatcher(local, userId -> peers, caller);
    }
}
