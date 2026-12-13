package com.zyd.game.gameserver.peer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.PeerResult;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.rpc.usercall.KickOutCodec;
import com.zyd.game.rpc.usercall.KickOutReply;
import com.zyd.game.rpc.usercall.KickOutRequest;
import com.zyd.game.rpc.usercall.RequestIdDedup;
import com.zyd.game.rpc.usercall.UserCallContract;

/**
 * {@code user.call.kickOut} 入站处理器的四条口径：<b>在线才踢、不在要显式回 USER_OFFLINE、
 * 同一 requestId 不执行两次、重试重放第一次的结论（而不是笼统的 DUPLICATE）、
 * 同一 requestId 换了内容明确拒绝</b>。
 *
 * <h2>为什么走完整的「契约 → 处理器 → 编解码」链路</h2>
 * 只测 {@link PeerKickOutOperation.KickOutService} 会漏掉两件最容易错的事：
 * ① 操作名（{@code @PeerContract} 前缀 + 方法名）与 {@link PeerKickOutOperation#OPERATION} 不一致 ——
 * 表现是对端永远收到 {@code UNSUPPORTED}；② codec 注册的键写错 —— 绑定期就抛，或运行期解不开载荷。
 * 所以用例直接 {@link PeerBindings#bind} 出处理器，再用 {@link KickOutCodec} 编解码。
 *
 * <h2>敏感性（1:1）</h2>
 * 把「先占用再执行」改成「先执行再占用」→ {@link #duplicateRequestIdIsNotExecutedTwice()} 红（踢了两次）；
 * 把重试回 {@code DUPLICATE} 而不是重放结论 → {@link #retryAfterOfflineStillReportsOffline()} 红；
 * 把 {@code USER_OFFLINE} 改成抛异常 → {@link #offlineUserReturnsUserOffline()} 红。
 */
public class PeerKickOutOperationTest {

    private final KickOutCodec codec = new KickOutCodec();

    /** 记录被踢的用户；{@link #online} 控制「这个人此刻在不在本进程」。 */
    private static final class RecordingTarget implements PeerKickOutOperation.Target {

        private final List<Long> kicked = new ArrayList<Long>();

        private boolean online = true;

        private int calls;

        @Override
        public boolean kickOut(long userId, String prompt) {
            calls++;
            if (!online) {
                return false;
            }
            kicked.add(userId);
            return true;
        }
    }

    @Test
    public void operationNameMatchesTheContract() {
        RecordingTarget target = new RecordingTarget();
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(UserCallContract.class,
                new PeerKickOutOperation.KickOutService(target, new RequestIdDedup()),
                Map.of(PeerKickOutOperation.METHOD_KICK_OUT, codec));

        assertEquals("操作名必须与契约生成的一致（不一致的表现是对端永远 UNSUPPORTED）",
                Set.of(PeerKickOutOperation.OPERATION), handlers.keySet());
    }

    @Test
    public void onlineUserIsKickedAndReturnsOk() {
        RecordingTarget target = new RecordingTarget();

        KickOutReply reply = call(handler(target), new KickOutRequest(1001L, "管理员把你踢下线", "req-1"));

        assertTrue(reply.kicked());
        assertEquals(KickOutReply.OK, reply.reason());
        assertEquals(List.of(1001L), target.kicked);
    }

    @Test
    public void offlineUserReturnsUserOffline() {
        RecordingTarget target = new RecordingTarget();
        target.online = false;

        KickOutReply reply = call(handler(target), new KickOutRequest(1002L, "提示", "req-2"));

        assertFalse("不在本进程不能静默成功，也不能抛（调用方要据此去问别的服）", reply.kicked());
        assertEquals(KickOutReply.USER_OFFLINE, reply.reason());
        assertTrue("不在线时不该记录「踢过」", target.kicked.isEmpty());
    }

    @Test
    public void duplicateRequestIdIsNotExecutedTwice() {
        RecordingTarget target = new RecordingTarget();
        PeerCallHandler handler = handler(target);
        KickOutRequest request = new KickOutRequest(1003L, "提示", "same-id");

        KickOutReply first = call(handler, request);
        KickOutReply second = call(handler, request);

        assertTrue("第一次应真的踢", first.kicked());
        assertTrue("重试重放的是第一次的结论（OK），不是笼统的 DUPLICATE", second.kicked());
        assertEquals(KickOutReply.OK, second.reason());
        assertEquals("同一个人只能被踢一次", List.of(1003L), target.kicked);
        assertEquals("第二次不能再调目标", 1, target.calls);
    }

    @Test
    public void retryAfterOfflineStillReportsOffline() {
        RecordingTarget target = new RecordingTarget();
        target.online = false;
        PeerCallHandler handler = handler(target);
        KickOutRequest request = new KickOutRequest(1004L, "提示", "offline-id");

        KickOutReply first = call(handler, request);
        KickOutReply second = call(handler, request);

        assertEquals(KickOutReply.USER_OFFLINE, first.reason());
        assertEquals("第一次没执行过任何动作，重试不能变成 DUPLICATE（那会被调用方读成『做过了』）",
                KickOutReply.USER_OFFLINE, second.reason());
        assertFalse(second.kicked());
        assertEquals("结论已定案，第二次不必再调目标", 1, target.calls);
    }

    @Test
    public void sameRequestIdWithAnotherUserIsNeitherExecutedNorReplayed() {
        RecordingTarget target = new RecordingTarget();
        target.online = false;
        PeerCallHandler handler = handler(target);

        KickOutReply first = call(handler, new KickOutRequest(1007L, "提示", "shared-id"));
        KickOutReply other = call(handler, new KickOutRequest(9999L, "提示", "shared-id"));

        assertEquals("第一次：这个人不在本进程", KickOutReply.USER_OFFLINE, first.reason());
        assertFalse(other.kicked());
        assertEquals("同一个 requestId 换了用户：不是重试，既不执行，也不能把「不在线」回给它",
                KickOutReply.REQUEST_ID_CONFLICT, other.reason());
        assertEquals("只有第一个用户被处理过", 1, target.calls);
    }

    @Test
    public void executionFailureIsRecordedAndNotReplayed() throws Exception {
        int[] calls = {0};
        PeerKickOutOperation.Target failing = (userId, prompt) -> {
            calls[0]++;
            throw new IllegalStateException("模拟执行期异常");
        };
        PeerCallHandler handler = PeerBindings.bind(UserCallContract.class,
                new PeerKickOutOperation.KickOutService(failing, new RequestIdDedup()),
                Map.of(PeerKickOutOperation.METHOD_KICK_OUT, codec)).get(PeerKickOutOperation.OPERATION);
        KickOutRequest request = new KickOutRequest(1005L, "提示", "failed-id");

        try {
            handler.handle(new PeerCall(PeerKickOutOperation.OPERATION, Map.of(),
                    codec.encodeRequest(new Object[] {request})));
            fail("执行异常必须抛给对端（对端据此判 FAILED，而不是成功）");
        } catch (Exception expected) {
            assertTrue("异常应带原因：" + expected, expected.toString().contains("模拟执行期异常")
                    || expected.getCause() != null);
        }
        KickOutReply second = call(handler, request);

        assertEquals("结果未知：重试不能报成功", KickOutReply.EXECUTION_FAILED, second.reason());
        assertFalse(second.kicked());
        assertEquals("at-most-once：异常后也不再重放执行", 1, calls[0]);
    }

    @Test
    public void wrongOrMissingTokenIsRejectedBeforeExecution() throws Exception {
        RecordingTarget target = new RecordingTarget();
        PeerCallHandler handler = PeerKickOutOperation.bind(target, "secret")
                .get(PeerKickOutOperation.OPERATION);
        KickOutRequest request = new KickOutRequest(1006L, "提示", "token-1");

        try {
            handler.handle(new PeerCall(PeerKickOutOperation.OPERATION, Map.of(),
                    codec.encodeRequest(new Object[] {request})));
            fail("没带口令必须拒绝，不能当成合法请求执行");
        } catch (PeerCallRejectedException expected) {
            assertEquals("BAD_TOKEN", expected.reason());
        }
        assertTrue("口令不对时不能踢人", target.kicked.isEmpty());
        assertEquals("口令不对时连目标都不该调（校验在去重与执行之前）", 0, target.calls);

        KickOutReply reply = callWithContext(handler, request, Map.of("token", "secret"));
        assertTrue("口令正确时正常执行", reply.kicked());
    }

    /** 建一次处理器（去重表随处理器存活 —— 这正是生产里的生命周期）。 */
    private PeerCallHandler handler(RecordingTarget target) {
        return PeerBindings.bind(UserCallContract.class,
                new PeerKickOutOperation.KickOutService(target, new RequestIdDedup()),
                Map.of(PeerKickOutOperation.METHOD_KICK_OUT, codec)).get(PeerKickOutOperation.OPERATION);
    }

    /** 走完整的「编解码 + 契约绑定」链路，返回解码后的响应。 */
    private KickOutReply call(PeerCallHandler handler, KickOutRequest request) {
        return callWithContext(handler, request, Map.of());
    }

    private KickOutReply callWithContext(PeerCallHandler handler, KickOutRequest request,
                                        Map<String, String> context) {
        try {
            PeerResult result = handler.handle(new PeerCall(PeerKickOutOperation.OPERATION, context,
                    codec.encodeRequest(new Object[] {request})));
            return (KickOutReply) codec.decodeReply(result.payload());
        } catch (Exception e) {
            throw new AssertionError("处理器不应抛异常（业务结论用 KickOutReply 表达）：" + e, e);
        }
    }
}
