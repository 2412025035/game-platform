package com.zyd.game.gameserver.peer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.PeerResult;

/**
 * 入站操作 {@code reload.config} 的契约：口令、{@code requestId} 去重、<b>先刷新再踢人</b>、不转发。
 *
 * <p><b>为什么去重必须有用例守</b>：不去重的表现不是报错，而是「同一次广播被投递两次 → 配置刷两遍、
 * <b>人也踢两遍</b>」—— 第二遍踢的是刚重连回来的玩家，而日志里两次都写着刷新成功。
 * 这类缺陷只能靠用例发现：重试与运维连点在正常网络下并不总是发生。
 *
 * <p><b>为什么「刷新失败不踢人」也要守</b>：刷新失败时若仍踢人，玩家重连进来拿到的还是旧配置，
 * 于是他会再被踢一次 —— 而发起方看到的是「对端回了 FAILED」，很自然会重发整批。
 */
public class PeerReloadOperationTest {

    private CountingTarget target;

    @Before
    public void resetDedupeTable() {
        // 去重表是进程级单例：不清会让用例之间互相污染（前一条的 requestId 让后一条被当成重复投递）。
        PeerReloadOperation.clearDedupeForTest();
        target = new CountingTarget();
    }

    @Test
    public void shouldReloadWithoutKickingByDefault() {
        PeerResult result = PeerReloadOperation.handle(call("r-1", "false", null), target, "");

        assertEquals(1, target.reloads);
        assertEquals("没要求 kick 就不能踢人：一次广播把全服踢掉是不可逆的运维事故", 0, target.kicks);
        assertEquals("对端回的摘要会原样回给发起方（逐台结论就靠它）",
                "handlers=4 failures=0", result.context().get("summary"));
    }

    @Test
    public void shouldKickAfterReloadWhenAsked() {
        PeerResult result = PeerReloadOperation.handle(call("r-1", "true", null), target, "");

        assertEquals("必须先刷新再踢人", "reload,kick", target.order.toString());
        assertTrue("踢人数要回给发起方，实际：" + result.context().get("summary"),
                result.context().get("summary").contains("kicked=7"));
    }

    @Test
    public void shouldRejectWhenTheTokenDoesNotMatch() {
        for (String token : new String[] {null, "", "wrong"}) {
            try {
                PeerReloadOperation.handle(call("r-1", "true", token), target, "s3cret");
                fail("口令不匹配必须拒绝：" + token);
            } catch (PeerCallRejectedException expected) {
                assertEquals("BAD_TOKEN", expected.reason());
            }
        }
        assertEquals("被拒的调用不能产生任何副作用", 0, target.reloads);
        assertEquals(0, target.kicks);
    }

    @Test
    public void shouldAcceptTheConfiguredToken() {
        PeerReloadOperation.handle(call("r-1", "false", "s3cret"), target, "s3cret");

        assertEquals(1, target.reloads);
    }

    @Test
    public void shouldIgnoreWhitespaceAroundTheConfiguredToken() {
        // 与其余入站操作同一口径（TokenGuard）：配置里值两侧的空白不算口令的一部分。
        PeerReloadOperation.handle(call("r-1", "false", "s3cret"), target, "  s3cret ");

        assertEquals("配置里的口令两侧带空白时也应通过", 1, target.reloads);
    }

    @Test
    public void shouldNotCheckWhenTheConfiguredTokenIsBlank() {
        PeerReloadOperation.handle(call("r-1", "false", null), target, "   ");

        assertEquals("纯空白的口令 = 没配口令 = 不校验", 1, target.reloads);
    }

    @Test
    public void shouldRequireRequestId() {
        try {
            PeerReloadOperation.handle(call(null, "false", null), target, "");
            fail("没有 requestId 必须拒绝：没有它就无法去重，重试会把配置刷两遍、人也踢两遍");
        } catch (PeerCallRejectedException expected) {
            assertEquals("NO_REQUEST_ID", expected.reason());
        }
        assertEquals(0, target.reloads);
    }

    @Test
    public void duplicateRequestIdMustNotReloadOrKickAgain() {
        PeerReloadOperation.handle(call("r-1", "true", null), target, "");

        PeerResult duplicate = PeerReloadOperation.handle(call("r-1", "true", null), target, "");

        assertEquals("重复投递只该白走一趟网络", 1, target.reloads);
        assertEquals("重复投递**绝不能**再踢一次：第二遍踢的是刚重连回来的玩家", 1, target.kicks);
        assertTrue("要能看出这是重复投递，实际：" + duplicate.context().get("summary"),
                duplicate.context().get("summary").contains("duplicate"));
    }

    @Test
    public void differentRequestIdsAreProcessedIndependently() {
        PeerReloadOperation.handle(call("r-1", "false", null), target, "");
        PeerReloadOperation.handle(call("r-2", "false", null), target, "");

        assertEquals("不同 requestId = 两次真实发布，都要刷", 2, target.reloads);
    }

    @Test
    public void reloadFailureMustNotKick() {
        target.failReload = true;

        try {
            PeerReloadOperation.handle(call("r-1", "true", null), target, "");
            fail("刷新失败必须抛（对端会收到 FAILED），不能回一个「成功但没刷」的结论");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("CommonConfig"));
        }
        assertEquals(0, target.kicks);
    }

    @Test
    public void shouldNotForwardAnything() {
        // 防环的全部实现就是「接收方只刷新、不转发」：Target 里没有任何「转发给下游」的方法。
        // 加了转发就必须先加跳数上限，那时这里会多出真正做扇出的方法，本断言会红。
        // 6 = reload / kickAllOnlineUsers / fingerprint / reloadTables（内容表）/ tablesSnapshotId
        //     / reloadParams（运营参数，2026-12-09 加）。
        assertEquals("接收方绝不转发（要加中转必须先加跳数上限，见类注释）", 6,
                PeerReloadOperation.Target.class.getDeclaredMethods().length);
    }

    @Test
    public void shouldReloadOnlyParamsWhenParamsFlagIsSet() {
        PeerResult result = PeerReloadOperation.handle(callParams("r-p1", "false"), target, "");

        assertEquals("params=true 只能刷参数缓存", 1, target.reloadParams);
        assertEquals("不能顺手把真配置与玩法配置也刷一遍（那是另一条链路）", 0, target.reloads);
        assertEquals("参数热更默认不踢人", 0, target.kicks);
        assertTrue(result.context().get("summary"), result.context().get("summary").contains("params keys="));
    }

    @Test
    public void paramsReloadSupportsKickWhenAsked() {
        PeerReloadOperation.handle(callParams("r-p1", "true"), target, "");

        assertEquals("参数刷新同样支持「先刷再踢」", "reloadParams,kick", target.order.toString());
    }

    @Test
    public void paramsReloadIsDedupedByRequestId() {
        PeerReloadOperation.handle(callParams("r-p1", "false"), target, "");
        PeerResult duplicate = PeerReloadOperation.handle(callParams("r-p1", "false"), target, "");

        assertEquals("同一次参数发布重复投递不该刷两遍", 1, target.reloadParams);
        assertTrue(duplicate.context().get("summary"), duplicate.context().get("summary").contains("duplicate"));
    }

    @Test
    public void shouldRejectParamsWhenTheDeploymentHasNoParamDb() {
        PeerReloadOperation.Target noParams = new PeerReloadOperation.Target() {
            @Override
            public String reload() {
                return "ok";
            }

            @Override
            public int kickAllOnlineUsers() {
                return 0;
            }

            @Override
            public String fingerprint() {
                return "";
            }
        };
        try {
            PeerReloadOperation.handle(callParams("r-p1", "false"), noParams, "");
            fail("没接运营参数库的部署收到 params=true 必须明确拒绝，不能回「成功但没刷」");
        } catch (PeerCallRejectedException expected) {
            assertEquals("UNSUPPORTED_PARAMS", expected.reason());
        }
    }

    @Test
    public void shouldReloadTablesWhenSnapshotDiffers() {
        target.tablesSnapshot = "a".repeat(64);

        PeerResult result = PeerReloadOperation.handle(
                call("r-1", "false", null, null, "b".repeat(64)), target, "");

        assertEquals("快照不同就必须换", 1, target.reloadTables);
        assertEquals("内容表热更默认不踢人", 0, target.kicks);
        assertTrue(result.context().get("summary"), result.context().get("summary").contains("snapshot="));
    }

    @Test
    public void shouldSkipWhenTablesSnapshotMatches() {
        target.tablesSnapshot = "c".repeat(64);

        PeerResult result = PeerReloadOperation.handle(
                call("r-1", "true", null, null, target.tablesSnapshot), target, "");

        assertEquals("同一份快照重复推送不该再换", 0, target.reloadTables);
        assertEquals("更不能踢人", 0, target.kicks);
        assertTrue(result.context().get("summary"), result.context().get("summary").contains("unchanged"));
    }

    @Test
    public void shouldRejectTablesWhenTheDeploymentDoesNotSupportIt() {
        PeerReloadOperation.Target fileOnly = new PeerReloadOperation.Target() {
            @Override
            public String reload() {
                return "ok";
            }

            @Override
            public int kickAllOnlineUsers() {
                return 0;
            }

            @Override
            public String fingerprint() {
                return "";
            }
        };
        try {
            PeerReloadOperation.handle(call("r-1", "false", null, null, "d".repeat(64)), fileOnly, "");
            fail("文件模式收到 tablesSnapshotId 必须明确拒绝，不能回一个「成功但没换」");
        } catch (PeerCallRejectedException e) {
            assertEquals("UNSUPPORTED_TABLES", e.reason());
        }
    }

    @Test
    public void shouldSkipReloadAndKickWhenTheFingerprintMatches() {
        target.fingerprint = "common=aa packageState=bb gameplay=disabled";

        PeerResult result = PeerReloadOperation.handle(
                call("r-1", "true", null, target.fingerprint), target, "");

        assertEquals("内容一样就是同一个版本：重读只会白读一遍", 0, target.reloads);
        assertEquals("**更不能踢人**：连点两次会把刚重连回来的玩家再踢一遍", 0, target.kicks);
        assertTrue("要能看出是「没变」而不是「刷了」，实际：" + result.context().get("summary"),
                result.context().get("summary").contains("unchanged"));
    }

    @Test
    public void shouldReloadWhenTheFingerprintDiffers() {
        target.fingerprint = "common=cc packageState=bb gameplay=disabled";

        PeerReloadOperation.handle(call("r-1", "true", null, "common=aa packageState=bb gameplay=disabled"),
                target, "");

        assertEquals("内容不同就必须重读（无论谁更新）", 1, target.reloads);
        assertEquals(1, target.kicks);
    }

    @Test
    public void shouldReloadWhenTheInitiatorSendsNoFingerprint() {
        PeerReloadOperation.handle(call("r-1", "false", null), target, "");

        assertEquals("旧发起方（不带指纹）必须仍然能用：退化成「一律刷新」", 1, target.reloads);
    }

    // ------------------------------------------------------------------ 测试样例

    private static PeerCall call(String requestId, String kick, String token) {
        return call(requestId, kick, token, null, null);
    }

    private static PeerCall call(String requestId, String kick, String token, String fingerprint) {
        return call(requestId, kick, token, fingerprint, null);
    }

    private static PeerCall call(String requestId, String kick, String token, String fingerprint,
                                 String tablesSnapshotId) {
        Map<String, String> context = new java.util.LinkedHashMap<String, String>();
        if (requestId != null) {
            context.put("requestId", requestId);
        }
        context.put("kick", kick);
        if (token != null) {
            context.put("token", token);
        }
        if (fingerprint != null) {
            context.put("fingerprint", fingerprint);
        }
        if (tablesSnapshotId != null) {
            context.put("tablesSnapshotId", tablesSnapshotId);
        }
        return new PeerCall(PeerReloadOperation.OPERATION, context, new byte[0]);
    }

    /** {@code params=true} 的调用：只刷运营参数（GM 的参数一键发布用）。 */
    private static PeerCall callParams(String requestId, String kick) {
        Map<String, String> context = new java.util.LinkedHashMap<String, String>();
        context.put("requestId", requestId);
        context.put("kick", kick);
        context.put("params", "true");
        return new PeerCall(PeerReloadOperation.OPERATION, context, new byte[0]);
    }

    private static final class CountingTarget implements PeerReloadOperation.Target {

        private int reloads;

        private int kicks;

        private boolean failReload;

        /** 本进程当前指纹；用例按需改它来构造「相同 / 不同」两种分支。 */
        private String fingerprint = "common=local packageState=local gameplay=disabled";

        /** 当前内容表快照；用例按需改它。 */
        private String tablesSnapshot = "";

        private int reloadTables;

        private int reloadParams;

        private final StringBuilder order = new StringBuilder();

        @Override
        public String reload() {
            if (failReload) {
                throw new IllegalStateException("Table 'resource.CommonConfig' doesn't exist");
            }
            reloads++;
            order.append(order.length() == 0 ? "reload" : ",reload");
            return "handlers=4 failures=0";
        }

        @Override
        public String reloadParams() {
            reloadParams++;
            order.append(order.length() == 0 ? "reloadParams" : ",reloadParams");
            return "params keys=42 status=env=dev keys=42 rounds=2";
        }

        @Override
        public int kickAllOnlineUsers() {
            kicks++;
            order.append(order.length() == 0 ? "kick" : ",kick");
            return 7;
        }

        @Override
        public String fingerprint() {
            return fingerprint;
        }

        @Override
        public String reloadTables(String snapshotId) {
            reloadTables++;
            tablesSnapshot = snapshotId;
            return "snapshot=" + snapshotId.substring(0, 12) + "，currency 188 行、stuff 15 行";
        }

        @Override
        public String tablesSnapshotId() {
            return tablesSnapshot;
        }
    }
}
