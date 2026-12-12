package com.zyd.game.gameserver.admin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.peer.ReloadBroadcast;
import com.zyd.game.gameserver.peer.ReloadBroadcastConfig;

/**
 * {@code reload_config [kick]} 的链路契约：<b>先刷新、再踢人</b>，刷新失败<b>不踢</b>。
 *
 * <h2>为什么这条顺序必须有用例守</h2>
 * 反过来的顺序（先踢再刷新）在代码里只差两行，但后果是：玩家重连进来的那一刻进程里还是旧配置，
 * 这次发布等于没生效，而运维看到的是「命令成功了、人也掉了」——
 * 于是他会再发一次，把刚重连回来的人又踢一遍。这种缺陷不会报错、日志也正常。
 *
 * <h2>为什么用子类而不是真的调 UserService</h2>
 * {@code UserService} / {@code UserManager} 是进程单例，类初始化就去读 {@code ServerEngine} 配置，
 * 用例里引用它们会把引擎拉起来（未初始化直接 NPE）。{@code AdminHandler_ReloadConfig} 把
 * 「刷新」与「踢人」各留了一个可覆写的实例方法，正是为了让这里能<b>不碰全局状态</b>地断言顺序。
 */
public class AdminHandler_ReloadConfigTest {

    @Test
    public void shouldBeRegisteredInTheDispatcherTable() {
        assertTrue("命令必须真的注册进表里（漏掉一行 put 的表现是 GM 敲命令回 UNSUPPORTED）",
                AdminCommandDispatcher.buildTable().containsKey(AdminHandler_ReloadConfig.COMMAND));
    }

    @Test
    public void withoutArgumentShouldOnlyReload() {
        Capturing handler = new Capturing(() -> "commonKeys=3 packageStateRows=2", () -> 99);

        handler.handleEvent(event());

        assertEquals(AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue("刷新摘要必须原样在前（运维按它判断刷到了什么），实际：" + handler.text,
                handler.text.startsWith("commonKeys=3 packageStateRows=2"));
        assertTrue("要顺带回刷库状态（reload_config 之后间隔可能刚变过），实际：" + handler.text,
                handler.text.contains("flush["));
        assertFalse("没带 kick 就不能踢人（周期刷新与手工刷新共用这条路径，误踢会把全服每 30 秒踢一次）",
                handler.kickCalled);
    }

    @Test
    public void withKickShouldReloadThenKickAndReportCount() {
        Capturing handler = new Capturing(() -> "commonKeys=3 packageStateRows=2", () -> 7);

        handler.handleEvent(event("kick"));

        assertEquals(AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue("必须先刷新、再踢人（顺序错了等于这次发布没生效）", handler.reloadCalled && handler.kickCalled);
        assertTrue("应答里要同时有刷新摘要与踢人数，实际：" + handler.text,
                handler.text.contains("commonKeys=3") && handler.text.contains("kicked=7"));
    }

    @Test
    public void kickArgumentIsCaseInsensitiveAndToleratesBlanks() {
        Capturing handler = new Capturing(() -> "ok", () -> 0);

        handler.handleEvent(event(" KICK "));

        assertTrue("GM 工具里大小写与空格都可能带上", handler.kickCalled);
    }

    @Test
    public void reloadFailureMustNotKick() {
        Capturing handler = new Capturing(() -> {
            throw new IllegalStateException("Table 'resource.CommonConfig' doesn't exist");
        }, () -> 7);

        handler.handleEvent(event("kick"));

        assertEquals("刷新失败要回 EXECUTE_FAIL", AdminResultCode.EXECUTE_FAIL, handler.resultCode);
        assertFalse("刷新失败时**不能**踢人：否则玩家会带着旧配置反复重连", handler.kickCalled);
        assertTrue("原因要带上，否则运维只能去翻日志，实际：" + handler.text,
                handler.text.contains("CommonConfig"));
    }

    @Test
    public void kickFailureMustStillReportThatReloadSucceeded() {
        Capturing handler = new Capturing(() -> "commonKeys=3 packageStateRows=2", () -> {
            throw new IllegalStateException("用户模块未安装");
        });

        handler.handleEvent(event("kick"));

        assertEquals(AdminResultCode.EXECUTE_FAIL, handler.resultCode);
        assertTrue("刷新已经生效，摘要必须回出去 —— 否则运维会再发一次，把刚重连的人又踢一遍，实际：" + handler.text,
                handler.text.contains("commonKeys=3"));
        assertTrue("要说清是「踢人失败」而不是「整条命令失败」，实际：" + handler.text,
                handler.text.contains("踢人失败"));
    }

    @Test
    public void shouldNotKickWhenArgumentIsSomethingElse() {
        Capturing handler = new Capturing(() -> "ok", () -> 1);

        handler.handleEvent(event("all"));

        assertFalse("只认 kick：把 all 也当成踢人，会让「我以为是别的参数」变成一次全服掉线",
                handler.kickCalled);
        assertEquals(AdminResultCode.SUCCESS, handler.resultCode);
    }

    @Test
    public void broadcastWithoutInstalledRuntimeMustSayDisabled() {
        Capturing handler = new Capturing(() -> "commonKeys=3", () -> 1);

        handler.handleEvent(event("broadcast"));

        assertEquals("运维明确要求了广播而没做成：不能回 SUCCESS（他会以为对端也刷了）",
                AdminResultCode.EXECUTE_FAIL, handler.resultCode);
        assertTrue("要说清是没装广播能力，实际：" + handler.text,
                handler.text.contains("broadcast=disabled"));
        assertTrue("本地刷新已经生效，摘要必须回出去", handler.text.contains("commonKeys=3"));
        assertFalse("广播不该顺手踢人", handler.kickCalled);
    }

    @Test
    public void broadcastShouldFanOutAndReportPerPeerOutcomes() {
        List<Map<String, String>> peerCalls = new ArrayList<Map<String, String>>();
        Capturing handler = new Capturing(() -> "commonKeys=3", () -> 1,
                () -> Optional.of(broadcast(peerCalls, "10.0.0.1:9600")));

        handler.handleEvent(event("broadcast"));

        assertEquals(AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue("应答要带 requestId 与逐台计数，实际：" + handler.text,
                handler.text.contains("broadcast=requestId=") && handler.text.contains("ok=1")
                        && handler.text.contains("failed=0"));
        assertTrue("逐台明细要指名对端，实际：" + handler.text, handler.text.contains("10.0.0.1:9600"));
        assertEquals("广播时对端不该被要求踢人", "false", peerCalls.get(0).get("kick"));
        assertFalse(handler.kickCalled);
    }

    @Test
    public void broadcastFailureOfAPeerMustStillReportReloadSucceeded() {
        Capturing handler = new Capturing(() -> "commonKeys=3", () -> 1,
                () -> Optional.of(broadcast(new ArrayList<Map<String, String>>(), "10.0.0.1:9600", true)));

        handler.handleEvent(event("broadcast"));

        assertEquals("有一台没刷上就是没做成（运维据此补那一台）",
                AdminResultCode.EXECUTE_FAIL, handler.resultCode);
        assertTrue("刷新摘要必须回出去，否则运维会整批重试、把已刷的服再刷一遍，实际：" + handler.text,
                handler.text.contains("commonKeys=3"));
        assertTrue("失败原因要逐台给出来，实际：" + handler.text,
                handler.text.contains("10.0.0.1:9600") && handler.text.contains("UNAVAILABLE"));
    }

    @Test
    public void kickAndBroadcastShouldRunReloadThenBroadcastThenLocalKick() {
        List<Map<String, String>> peerCalls = new ArrayList<Map<String, String>>();
        Capturing handler = new Capturing(() -> "commonKeys=3", () -> 5,
                () -> Optional.of(broadcast(peerCalls, "10.0.0.1:9600")));

        handler.handleEvent(event("kick", "broadcast"));

        assertEquals("本地刷新 → 扇出 → 本地踢人（顺序错了等于对端刷的是另一版）",
                List.of("reload", "broadcast", "kick"), handler.order);
        assertEquals("kick 要透传给对端（它自己也要踢）", "true", peerCalls.get(0).get("kick"));
        assertEquals(AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue("应答要同时有刷新摘要、广播结论与踢人数，实际：" + handler.text,
                handler.text.contains("commonKeys=3") && handler.text.contains("broadcast=requestId=")
                        && handler.text.contains("kicked=5"));
    }

    @Test
    public void broadcastArgumentIsCaseInsensitive() {
        Capturing handler = new Capturing(() -> "ok", () -> 1,
                () -> Optional.of(broadcast(new ArrayList<Map<String, String>>(), "10.0.0.1:9600")));

        handler.handleEvent(event(" BROADCAST "));

        assertTrue("GM 工具里大小写与空格都可能带上", handler.broadcastCalled);
    }

    @Test
    public void leafNodeMustReportDisabledInsteadOfPretendingToBroadcast() {
        // 拓扑里只有本节点：没有要通知的人。
        // 这时回「peers=0 ok=0 failed=0」会让运维以为广播发过了。
        Capturing handler = new Capturing(() -> "commonKeys=3", () -> 1,
                () -> Optional.of(new ReloadBroadcast(
                        new ReloadBroadcastConfig(1_000L, "secret"),
                        (peer, context) -> "should not be called", ReloadBroadcast.Peers.empty())));

        handler.handleEvent(event("broadcast"));

        assertEquals(AdminResultCode.EXECUTE_FAIL, handler.resultCode);
        assertTrue("要说明是「只收不发」，实际：" + handler.text,
                handler.text.contains("broadcast=disabled") && handler.text.contains("nodeconfig"));
        assertTrue("本地刷新已生效，摘要必须回出去", handler.text.contains("commonKeys=3"));
    }

    @Test
    public void explicitNodeArgumentMustBeRejectedWhenItIsNotANumberAndNothingRuns() {
        Capturing handler = new Capturing(() -> "commonKeys=3", () -> 1,
                () -> Optional.of(broadcast(new ArrayList<Map<String, String>>(), "10.0.0.1:9600")));

        handler.handleEvent(event("broadcast", "node=abc"));

        assertEquals("敲错的 node= 不能退化成「没指定」而扇出全服", AdminResultCode.EXECUTE_FAIL,
                handler.resultCode);
        assertTrue("要指名是哪一段不合法，实际：" + handler.text, handler.text.contains("node=abc")
                || handler.text.contains("「abc」"));
        assertFalse("参数非法时不该刷新，更不该广播", handler.reloadCalled);
        assertFalse(handler.broadcastCalled);
    }

    @Test
    public void explicitNodeArgumentMustLimitTheFanOut() {
        List<String> called = new ArrayList<String>();
        Capturing handler = new Capturing(() -> "commonKeys=3", () -> 1,
                () -> Optional.of(new ReloadBroadcast(new ReloadBroadcastConfig(1_000L, ""),
                        (peer, context) -> {
                            called.add(peer);
                            return "ok";
                        }, new ReloadBroadcast.Peers() {
                            @Override
                            public List<String> all() {
                                return List.of("10.0.0.1:9600", "10.0.0.2:9600");
                            }

                            @Override
                            public Optional<String> of(int nodeId) {
                                return nodeId == 2 ? Optional.of("10.0.0.2:9600") : Optional.empty();
                            }
                        })));

        handler.handleEvent(event("broadcast", "node=2"));

        assertEquals(AdminResultCode.SUCCESS, handler.resultCode);
        assertEquals("只该通知 node=2", List.of("10.0.0.2:9600"), called);
    }

    @Test
    public void unchangedPeerMustBeReportedAsSuchNotAsAFailure() {
        // 对端回 unchanged = 内容一样、没重读也没踢人：这是**正常**结论，
        // 命令必须回 SUCCESS，否则运维会去「重试」，而重试也只会得到同一个 unchanged。
        Capturing handler = new Capturing(() -> "commonKeys=3", () -> 1,
                () -> Optional.of(new ReloadBroadcast(
                        new ReloadBroadcastConfig(1_000L, ""),
                        (peer, context) -> "unchanged common=aa packageState=bb gameplay=disabled",
                        fixedPeers("10.0.0.1:9600"))));

        handler.handleEvent(event("broadcast"));

        assertEquals(AdminResultCode.SUCCESS, handler.resultCode);
        assertTrue("要能一眼看出「没变」，实际：" + handler.text, handler.text.contains("unchanged"));
        assertFalse(handler.kickCalled);
    }

    // ------------------------------------------------------------------ 测试样例

    private static AdminRequestEvent event(String... cmdArgs) {
        Session session = (Session) Proxy.newProxyInstance(AdminHandler_ReloadConfigTest.class.getClassLoader(),
                new Class<?>[] {Session.class}, (proxy, method, args) -> null);
        return new AdminRequestEvent(session, "gm", AdminHandler_ReloadConfig.COMMAND, cmdArgs);
    }

    /**
     * 造一台「会失败的对端」或「会成功的一台」，并把调用上下文记进 {@code peerCalls}。
     *
     * <p>用假调用器而不是起 gRPC：本用例要断言的是<b>顺序与应答拼装</b>，
     * 真连接会把失败原因变成「连不上」，于是「逐台结论」与「整体失败」看起来一模一样。
     */
    private static ReloadBroadcast broadcast(List<Map<String, String>> peerCalls, String peer) {
        return broadcast(peerCalls, peer, false);
    }

    private static ReloadBroadcast broadcast(List<Map<String, String>> peerCalls, String peer, boolean failing) {
        return new ReloadBroadcast(new ReloadBroadcastConfig(1_000L, ""), (target, context) -> {
            peerCalls.add(context);
            if (failing) {
                throw new IllegalStateException("transport=UNAVAILABLE");
            }
            return "handlers=4 failures=0";
        }, fixedPeers(peer));
    }

    /** 地址簿里只有一个节点（node 1 → {@code address}）。 */
    private static ReloadBroadcast.Peers fixedPeers(String address) {
        return new ReloadBroadcast.Peers() {
            @Override
            public List<String> all() {
                return List.of(address);
            }

            @Override
            public Optional<String> of(int nodeId) {
                return nodeId == 1 ? Optional.of(address) : Optional.empty();
            }
        };
    }

    /** 截获应答 + 记录调用顺序（{@code sendAdminResponse} 不是 final 就是为了这个）。 */
    private static final class Capturing extends AdminHandler_ReloadConfig {

        private final java.util.function.Supplier<String> reload;

        private final java.util.function.IntSupplier kick;

        private final java.util.function.Supplier<Optional<ReloadBroadcast>> broadcast;

        private int resultCode = Integer.MIN_VALUE;

        private String text;

        private boolean reloadCalled;

        private boolean kickCalled;

        private boolean broadcastCalled;

        private final List<String> order = new ArrayList<String>();

        private Capturing(java.util.function.Supplier<String> reload, java.util.function.IntSupplier kick) {
            this(reload, kick, Optional::empty);
        }

        private Capturing(java.util.function.Supplier<String> reload, java.util.function.IntSupplier kick,
                          java.util.function.Supplier<Optional<ReloadBroadcast>> broadcast) {
            super("test");
            this.reload = reload;
            this.kick = kick;
            this.broadcast = broadcast;
        }

        @Override
        String reloadConfig() {
            reloadCalled = true;
            order.add("reload");
            return reload.get();
        }

        @Override
        int kickAllOnlineUsers() {
            kickCalled = true;
            order.add("kick");
            return kick.getAsInt();
        }

        @Override
        Optional<ReloadBroadcast> broadcast() {
            broadcastCalled = true;
            order.add("broadcast");
            return broadcast.get();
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
