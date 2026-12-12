package com.zyd.game.gameserver.peer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.Test;

/**
 * {@link ReloadBroadcast} 的扇出契约：<b>逐台给结论</b>、{@code requestId} 唯一且逐台一致、
 * {@code kick} 原样透传、口令配了才带、收件人来自地址簿（而不是配置）。
 *
 * <p><b>为什么「逐台」必须有用例守</b>：折成一个布尔值只差一行代码，但后果是
 * 「三台里挂一台」只能整批重试 —— 而那会把已经刷新的两台再刷一遍，并在 {@code kick} 时
 * 把刚重连回来的玩家再踢一遍。逐台结论是运维决定「补哪几台」的唯一依据。
 *
 * <p><b>为什么断言 {@code requestId} 在两次广播之间不同</b>：接收方按它去重。若它退化成常量
 * （例如被写成字段或固定串），<b>第二次</b>配置发布会被对端当成重复投递而<b>静默不刷</b> ——
 * 现象是「第一次广播有效、之后全部无效」，而每次的应答都是 {@code ok=N failed=0}。
 */
public class ReloadBroadcastTest {

    private static final String PEER_A = "10.0.0.1:9600";

    private static final String PEER_B = "10.0.0.2:9600";

    @Test
    public void shouldCollectPerPeerOutcomesInsteadOfFoldingIntoOneBoolean() {
        Map<String, Map<String, String>> seen = new LinkedHashMap<String, Map<String, String>>();
        ReloadBroadcast broadcast = new ReloadBroadcast(config(), (peer, context) -> {
            seen.put(peer, context);
            if (PEER_B.equals(peer)) {
                throw new IllegalStateException("transport=UNAVAILABLE");
            }
            return "handlers=4 failures=0";
        }, peers(PEER_A, PEER_B));

        ReloadBroadcast.Outcome outcome = broadcast.broadcast(false);

        assertEquals("一台成功一台失败：结论必须逐台保留", 1, outcome.okCount());
        assertEquals(1, outcome.failedCount());
        assertTrue("摘要要能一眼看出几台成功几台失败，实际：" + outcome.summary(),
                outcome.summary().contains("peers=2") && outcome.summary().contains("ok=1")
                        && outcome.summary().contains("failed=1"));
        assertTrue("明细要指名是哪台、失败原因是什么，实际：" + outcome.detail(),
                outcome.detail().contains(PEER_A) && outcome.detail().contains(PEER_B)
                        && outcome.detail().contains("UNAVAILABLE"));
        assertTrue("成功那台要带对端回的摘要，实际：" + outcome.detail(),
                outcome.detail().contains("handlers=4"));
        assertEquals("每台都要被调用一次", 2, seen.size());
    }

    @Test
    public void shouldUseOneRequestIdPerBroadcastAndADifferentOneNextTime() {
        List<Map<String, String>> calls = new ArrayList<Map<String, String>>();
        ReloadBroadcast broadcast = new ReloadBroadcast(config(), (peer, context) -> {
            calls.add(context);
            return "ok";
        }, peers(PEER_A, PEER_B));

        ReloadBroadcast.Outcome first = broadcast.broadcast(false);
        ReloadBroadcast.Outcome second = broadcast.broadcast(false);

        assertFalse("requestId 不能为空：接收方靠它去重", first.requestId().isEmpty());
        assertEquals("一次广播里逐台必须同一个 requestId（否则对端去重表只会挡住一半）",
                calls.get(0).get("requestId"), calls.get(1).get("requestId"));
        assertEquals(first.requestId(), calls.get(0).get("requestId"));
        assertNotEquals("两次广播必须不同：退化成常量会让第二次起全部被当成重复投递而静默不刷",
                first.requestId(), second.requestId());
    }

    @Test
    public void shouldPassKickThroughToEveryPeer() {
        List<String> kicks = new ArrayList<String>();
        ReloadBroadcast broadcast = new ReloadBroadcast(config(), (peer, context) -> {
            kicks.add(context.get("kick"));
            return "ok";
        }, peers(PEER_A, PEER_B));

        broadcast.broadcast(true);
        broadcast.broadcast(false);

        assertEquals("kick 要原样透传（对端据此决定是否也踢人）", List.of("true", "true", "false", "false"), kicks);
    }

    @Test
    public void shouldSendTheTokenOnlyWhenConfigured() {
        List<Map<String, String>> calls = new ArrayList<Map<String, String>>();
        ReloadBroadcast withoutToken = new ReloadBroadcast(config(), (peer, context) -> {
            calls.add(context);
            return "ok";
        }, peers(PEER_A));
        ReloadBroadcast withToken = new ReloadBroadcast(
                new ReloadBroadcastConfig(1_000L, "s3cret"), (peer, context) -> {
                    calls.add(context);
                    return "ok";
                }, peers(PEER_A));

        withoutToken.broadcast(false);
        withToken.broadcast(false);

        assertNull("没配口令就不要带 token（免得让人以为鉴权生效了）", calls.get(0).get("token"));
        assertEquals("配了必须带", "s3cret", calls.get(1).get("token"));
    }

    @Test
    public void shouldReportNothingToDoWhenNodeconfigHasNoOtherNodes() {
        ReloadBroadcast broadcast = new ReloadBroadcast(config(1_000L, ""),
                (peer, context) -> {
                    throw new AssertionError("没有对端时不该发起任何调用");
                }, ReloadBroadcast.Peers.empty());

        assertFalse(broadcast.enabled());
        ReloadBroadcast.Outcome outcome = broadcast.broadcast(true);

        assertEquals(0, outcome.peers().size());
        assertEquals(0, outcome.failedCount());
    }

    @Test
    public void shouldFanOutOnlyToTheNodesNamedOnTheCommandLine() {
        List<String> called = new ArrayList<String>();
        ReloadBroadcast broadcast = new ReloadBroadcast(config(), (peer, context) -> {
            called.add(peer);
            return "ok";
        }, peers(PEER_A, PEER_B));

        ReloadBroadcast.Outcome outcome = broadcast.broadcastToNodes(List.of(2), false);

        assertEquals("node=2 只该打给 10.0.0.2:9600，地址仍从 nodeconfig 取",
                List.of(PEER_B), called);
        assertEquals(1, outcome.okCount());
    }

    @Test
    public void shouldReportAnUnknownNodeAsAFailureInsteadOfSkippingIt() {
        ReloadBroadcast broadcast = new ReloadBroadcast(config(), (peer, context) -> "ok",
                peers(PEER_A));

        ReloadBroadcast.Outcome outcome = broadcast.broadcastToNodes(List.of(9), false);

        assertEquals("节点 id 敲错时静默跳过会得到「其余全成功」，看起来像发对了", 1, outcome.failedCount());
        assertTrue("要指名是哪个节点没登记，实际：" + outcome.detail(),
                outcome.detail().contains("node=9") && outcome.detail().contains("nodeconfig"));
    }

    @Test
    public void shouldSendTheFingerprintSoThePeerCanSkipUnchangedReloads() {
        List<Map<String, String>> calls = new ArrayList<Map<String, String>>();
        String fingerprint = "common=aa packageState=bb gameplay=disabled";
        ReloadBroadcast broadcast = new ReloadBroadcast(config(), (peer, context) -> {
            calls.add(context);
            return "ok";
        }, peers(PEER_A), () -> fingerprint);

        broadcast.broadcast(false);

        assertEquals("发起方刚重读过，它的指纹就是库里的当前内容：接收方靠它判断要不要重读",
                fingerprint, calls.get(0).get("fingerprint"));
    }

    @Test
    public void shouldReadTheFingerprintPerBroadcastInsteadOfOnceAtConstruction() {
        List<Map<String, String>> calls = new ArrayList<Map<String, String>>();
        StringBuilder current = new StringBuilder("common=v1");
        ReloadBroadcast broadcast = new ReloadBroadcast(config(), (peer, context) -> {
            calls.add(context);
            return "ok";
        }, peers(PEER_A), () -> current.toString());

        broadcast.broadcast(false);
        current.setLength(0);
        current.append("common=v2");
        broadcast.broadcast(false);

        assertEquals("构造时取一次会固定在启动那一刻：表现是「永远一样」或「永远不一样」",
                "common=v1", calls.get(0).get("fingerprint"));
        assertEquals("common=v2", calls.get(1).get("fingerprint"));
    }

    @Test
    public void shouldOmitTheFingerprintWhenNoneIsAvailable() {
        List<Map<String, String>> calls = new ArrayList<Map<String, String>>();
        ReloadBroadcast broadcast = new ReloadBroadcast(config(), (peer, context) -> {
            calls.add(context);
            return "ok";
        }, peers(PEER_A), () -> "");

        broadcast.broadcast(false);

        assertNull("空指纹不要带：接收方会把它当成「内容不同」，白刷一遍", calls.get(0).get("fingerprint"));
    }

    private static ReloadBroadcastConfig config() {
        return config(1_000L, "");
    }

    private static ReloadBroadcastConfig config(long deadlineMs, String token) {
        return new ReloadBroadcastConfig(deadlineMs, token);
    }

    /** 假地址簿：{@code PEER_A → node 1}、{@code PEER_B → node 2}。 */
    private static ReloadBroadcast.Peers peers(String... addresses) {
        Map<Integer, String> byNode = new LinkedHashMap<Integer, String>();
        for (int i = 0; i < addresses.length; i++) {
            byNode.put(Integer.valueOf(i + 1), addresses[i]);
        }
        return new ReloadBroadcast.Peers() {
            @Override
            public List<String> all() {
                return List.copyOf(byNode.values());
            }

            @Override
            public Optional<String> of(int nodeId) {
                return Optional.ofNullable(byNode.get(Integer.valueOf(nodeId)));
            }
        };
    }
}
