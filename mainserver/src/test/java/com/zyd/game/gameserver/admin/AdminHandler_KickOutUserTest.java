package com.zyd.game.gameserver.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.peer.UserCallDispatcher;
import com.zyd.game.gameserver.peer.UserCallRouter;
import com.zyd.game.gameserver.peer.ZoneUserCallRouter;
import com.zyd.game.rpc.peer.PeerResult;
import com.zyd.game.rpc.usercall.KickOutCodec;
import com.zyd.game.rpc.usercall.KickOutReply;
import com.zyd.game.rpc.usercall.KickOutRequest;

/**
 * {@code kick_out_user} 的两条语义：<b>{@code *}/{@code all} 只踢本地；显式 id 走投递器并逐用户给结论</b>。
 *
 * <h2>为什么两条语义必须分开守</h2>
 * 把 {@code all} 也接到投递器上，会让「踢这台服的所有人」变成「踢所有服的所有人」——
 * 而命令名字、GM 界面、运维的理解都还是前者。反过来把显式 id 只走本地，
 * 跨进程踢人会「成功但没踢到人」，GM 应答里看不出来。
 *
 * <h2>为什么断言 requestId 必须按用户派生</h2>
 * 接收方去重表只按 {@code requestId} 判重。一批共用一个 id 时，第一个用户执行完，
 * 第二个用户在同一台对端会被判成 {@code DUPLICATE} 而<b>不执行</b> —— 应答看起来却像处理过了。
 *
 * <h2>敏感性（1:1）</h2>
 * 把显式 id 改回本地直调 → {@link #explicitIdsUseDispatcherAndReportPerUserOutcomes()} 红；
 * 把 requestId 改成整批共用一个 → {@link #requestIdIsDerivedPerUser()} 红。
 */
public class AdminHandler_KickOutUserTest {

    private static final KickOutCodec CODEC = new KickOutCodec();

    /** 假对端：按线格式把应答编码，走的是与生产相同的「编解码 → 投递器解码」路径。 */
    private static PeerResult encoded(KickOutReply reply) {
        return PeerResult.of(CODEC.encodeReply(reply));
    }

    @Test
    public void shouldBeRegisteredInTheDispatcherTable() {
        assertTrue("命令必须真的注册进表里（漏掉一行 put 的表现是 GM 敲命令回 UNSUPPORTED）",
                AdminCommandDispatcher.buildTable().containsKey(AdminHandler_KickOutUser.COMMAND));
    }

    @Test
    public void allKeepsLocalSemanticsAndDoesNotAskPeers() {
        Capturing handler = new Capturing();
        handler.online = List.of(1L, 2L);
        handler.localKicks.put(1L, true);
        handler.localKicks.put(2L, false);
        handler.dispatcher = Optional.of(new UserCallDispatcher(
                (userId, prompt) -> {
                    fail("all/* 不能走投递器：它表示「这台服上的所有人」");
                    return false;
                },
                userId -> List.of("p1:1"),
                (peer, call, requestPayload) -> {
                    fail("all/* 不能扇出到对端");
                    return encoded(KickOutReply.ok());
                }));

        handler.handleEvent(event("*"));

        assertEquals(AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue("应答形状保持与改造前一致：" + handler.text,
                handler.text.contains("total kick out user num=1")
                        && handler.text.contains("kicked out user id list=1"));
        assertFalse("all/* 不该去取投递器", handler.dispatcherQueried);
        assertEquals("只踢了在线的那一个", List.of(1L, 2L), handler.kickedLocally);
    }

    @Test
    public void explicitIdsUseDispatcherAndReportPerUserOutcomes() {
        Capturing handler = new Capturing();
        handler.dispatcher = Optional.of(new UserCallDispatcher(
                (userId, prompt) -> false,
                userId -> List.of("p1:1"),
                (peer, call, requestPayload) -> {
                    KickOutRequest request = (KickOutRequest) CODEC.decodeRequest(requestPayload)[0];
                    return encoded(request.userId() == 100L ? KickOutReply.userOffline() : KickOutReply.ok());
                }));

        handler.handleEvent(event("100,200"));

        assertEquals(AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue("汇总要能一眼分开「不在线」「没路由」与「没结论」：" + handler.text,
                handler.text.contains("total=2 kicked=1 offline=1 noRoute=0 failed=0"));
        assertTrue(handler.text.contains("userId=100"));
        assertTrue(handler.text.contains("userId=200"));
        assertTrue("成功的那个要写清是哪台完成：" + handler.text,
                handler.text.contains("kicked=true reason=OK detail=p1:1"));
        assertFalse("走投递器时不该再直调本地（否则本地会被踢两次）", handler.kickedLocally.contains(100L));
    }

    @Test
    public void peerFailureIsReportedAsFailureAndCommandFails() {
        Capturing handler = new Capturing();
        handler.dispatcher = Optional.of(new UserCallDispatcher(
                (userId, prompt) -> false,
                userId -> List.of("p1:1"),
                (peer, call, requestPayload) -> {
                    throw new IllegalStateException("transport=DEADLINE_EXCEEDED");
                }));

        handler.handleEvent(event("300"));

        assertEquals("有目标没给出结论时命令不能回 SUCCESS（否则运维不会去核实）",
                AdminResultCode.EXECUTE_FAIL, handler.resultCode);
        assertTrue(handler.text.contains("total=1 kicked=0 offline=0 noRoute=0 failed=1"));
        assertTrue(handler.text.contains("reason=FAILED"));
        assertTrue("明细要能定位到是哪台：" + handler.text, handler.text.contains("p1:1"));
    }

    @Test
    public void noRouteIsCountedSeparatelyAndCommandFails() {
        Capturing handler = new Capturing();
        handler.dispatcher = Optional.of(new UserCallDispatcher(
                (userId, prompt) -> false,
                userId -> {
                    throw new UserCallRouter.NoRouteException(ZoneUserCallRouter.REASON_NO_ROUTE,
                            "zoneId=77 没有配对端");
                },
                (peer, call, requestPayload) -> {
                    fail("路由失败时不该去问任何对端");
                    return encoded(KickOutReply.ok());
                }));

        handler.handleEvent(event("500"));

        assertEquals("没路由要让运维知道要改配置，命令不能回 SUCCESS", AdminResultCode.EXECUTE_FAIL,
                handler.resultCode);
        assertTrue(handler.text.contains("total=1 kicked=0 offline=0 noRoute=1 failed=0"));
        assertTrue(handler.text.contains("reason=NO_ROUTE"));
        assertTrue("明细要带区号：" + handler.text, handler.text.contains("77"));
    }

    @Test
    public void requestIdIsDerivedPerUser() {
        Capturing handler = new Capturing();
        List<String> requestIds = new ArrayList<String>();
        handler.dispatcher = Optional.of(new UserCallDispatcher(
                (userId, prompt) -> false,
                userId -> List.of("p1:1"),
                (peer, call, requestPayload) -> {
                    requestIds.add(call.requestId());
                    return encoded(KickOutReply.ok());
                }));

        handler.handleEvent(event("100,200"));

        assertEquals(2, requestIds.size());
        assertEquals("一批共用一个 requestId 会让第二个用户被对端判成 DUPLICATE 而不执行",
                2, new HashSet<String>(requestIds).size());
        assertTrue("requestId 要带 userId 便于对端日志核对：" + requestIds,
                requestIdContains(requestIds, "/100") && requestIdContains(requestIds, "/200"));
    }

    @Test
    public void localFailureDoesNotAbortBatchOrReportOffline() {
        Capturing handler = new Capturing();
        handler.failLocalKicks = true;

        handler.handleEvent(event("400,401"));

        assertEquals(AdminResultCode.EXECUTE_FAIL, handler.resultCode);
        assertTrue(handler.text.contains("total=2 kicked=0 offline=0 noRoute=0 failed=2"));
        assertEquals(List.of(400L, 401L), handler.kickedLocally);
    }

    @Test
    public void withoutDispatcherExplicitIdsFallBackToLocal() {
        Capturing handler = new Capturing();
        handler.localKicks.put(400L, true);

        handler.handleEvent(event("400"));

        assertEquals(AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue("未启用投递时仍要给出同样形状的结论：" + handler.text,
                handler.text.contains("total=1 kicked=1 offline=0 noRoute=0 failed=0"));
        assertTrue("要说明这是本地兜底，不要让人以为跨进程生效了：" + handler.text,
                handler.text.contains("未启用跨进程投递"));
    }

    private static boolean requestIdContains(List<String> requestIds, String suffix) {
        for (String requestId : requestIds) {
            if (requestId.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    private static AdminRequestEvent event(String... cmdArgs) {
        Session session = (Session) Proxy.newProxyInstance(AdminHandler_KickOutUserTest.class.getClassLoader(),
                new Class<?>[] {Session.class}, (proxy, method, args) -> null);
        return new AdminRequestEvent(session, "gm", AdminHandler_KickOutUser.COMMAND, cmdArgs);
    }

    /** 用接缝替掉 {@code UserService}：那个单例类初始化就会去读引擎配置。 */
    private static final class Capturing extends AdminHandler_KickOutUser {

        private List<Long> online = List.of();

        /** userId → 本地踢人结果；没配 = false（不在线）。 */
        private final Map<Long, Boolean> localKicks = new HashMap<Long, Boolean>();

        private final List<Long> kickedLocally = new ArrayList<Long>();

        private Optional<UserCallDispatcher> dispatcher = Optional.empty();

        private boolean dispatcherQueried;

        private boolean failLocalKicks;

        private int resultCode = Integer.MIN_VALUE;

        private String text;

        private Capturing() {
            super("test");
        }

        @Override
        List<Long> onlineUserIdsForAll() {
            return online;
        }

        @Override
        boolean kickOutLocally(long userId, String kickOutPrompt) {
            kickedLocally.add(userId);
            if (failLocalKicks) {
                throw new IllegalStateException("redis unavailable");
            }
            return Boolean.TRUE.equals(localKicks.get(userId));
        }

        @Override
        Optional<UserCallDispatcher> userCallDispatcher() {
            dispatcherQueried = true;
            return dispatcher;
        }

        @Override
        protected void sendAdminResponse(int resultCode, String resultDescription, Session session) {
            if (this.resultCode != Integer.MIN_VALUE) {
                fail("一条命令只能回一条应答（多回会让 GM 工具读到上一条的结果）");
            }
            this.resultCode = resultCode;
            this.text = resultDescription;
        }
    }
}
