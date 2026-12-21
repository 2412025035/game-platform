package com.zyd.game.gm.user;

import static com.zyd.game.gm.user.GmItemCommandTestSupport.oneRow;
import static com.zyd.game.gm.user.GmItemCommandTestSupport.row;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/**
 * 受理状态机：<b>先落意图、再领派发权、最后写结果</b>，以及三种结论的落点。
 *
 * <p>这些断言守的是「资产变更的证据链」，不是某个返回值：
 * <ul>
 *   <li>意图必须<b>先于</b>派发落库（反过来会留下「发出去了但没人知道」）；</li>
 *   <li>重试必须复用<b>同一个</b> {@code commandId}（换 id 就等于换一条命令，对端判重失效）；</li>
 *   <li>没拿到应答是 {@code UNKNOWN} 而不是 {@code REJECTED}（后者会让人换 id 重发 → 多发）；</li>
 *   <li>{@code PROCESSING} 未过期时不发第二次（两个操作员同时点重试只有一个真正派发）。</li>
 * </ul>
 */
class GmItemGrantServiceTest {

    private final GmItemCommandTestSupport.FakeStore store = new GmItemCommandTestSupport.FakeStore();

    private final GmItemCommandTestSupport.FakeClient client = new GmItemCommandTestSupport.FakeClient();

    private final GmItemCommandTestSupport.FakeApprovalStore approvals =
            new GmItemCommandTestSupport.FakeApprovalStore();

    private final GmItemCommandTestSupport.FakeRuleStore rules = new GmItemCommandTestSupport.FakeRuleStore();

    private final AtomicLong now = new AtomicLong(1_000_000L);

    /** 默认不要求审批：这些用例守的是派发状态机本身，不是审批策略。 */
    private GmItemGrantService service() {
        return new GmItemGrantService(store, client, rules, approvals, false, now::get, () -> "cmd-1", 60_000L);
    }

    @Test
    void submitPersistsIntentBeforeDispatch() {
        GmItemCommand result = service().submit("alice", 7L, "GM_GRANT", oneRow());

        assertEquals(List.of("insert:ACCEPTED", "claim", "finish:COMMITTED"), store.log,
                "顺序必须是 落意图 → 领派发权 → 写结果");
        assertEquals(1, client.calls.size());
        assertEquals("cmd-1", client.calls.get(0));
        assertEquals(GmItemCommandStatus.COMMITTED, result.status());
        assertEquals("SUCCESS", result.resultCode());
        assertEquals(1, result.attemptCount());
    }

    @Test
    void businessRejectionIsFinalAndNotRetried() {
        client.next = new GmItemGrantView("cmd-1", GmItemGrantView.OUTCOME_REJECTED, "EXCEED_LIMIT",
                "超出持有上限：currency:1x500");

        GmItemCommand rejected = service().submit("alice", 7L, "GM_GRANT", oneRow());

        assertEquals(GmItemCommandStatus.REJECTED, rejected.status());
        assertEquals("EXCEED_LIMIT", rejected.resultCode());
        assertTrue(rejected.resultDetail().contains("上限"), "拒绝原因要留给人看");
        assertTrue(rejected.isFinal());

        // 终态再推进一次：不发第二次（同样的输入只会得到同样的拒绝）。
        GmItemGrantService service = service();
        assertEquals(GmItemCommandStatus.REJECTED, service.dispatch("cmd-1").status());
        assertEquals(1, client.calls.size());
    }

    @Test
    void unreachableIsUnknownAndRetryReusesTheSameCommandId() {
        client.nextError = new UserItemUnavailableException(
                UserItemUnavailableException.REASON_UNREACHABLE, "连不上 127.0.0.1:16043", null);

        GmItemCommand unknown = service().submit("alice", 7L, "GM_GRANT", oneRow());

        assertEquals(GmItemCommandStatus.UNKNOWN, unknown.status(),
                "没拿到应答可能是「已经执行了」：不能记成 REJECTED");
        assertEquals(UserItemUnavailableException.REASON_UNREACHABLE, unknown.resultCode());
        assertEquals(1, unknown.attemptCount());

        client.next = new GmItemGrantView("cmd-1", GmItemGrantView.OUTCOME_COMMITTED, "SUCCESS", "");
        GmItemCommand committed = service().dispatch("cmd-1");

        assertEquals(GmItemCommandStatus.COMMITTED, committed.status());
        assertEquals(List.of("cmd-1", "cmd-1"), client.calls, "重试必须复用同一个命令身份");
        assertEquals(2, committed.attemptCount());
    }

    @Test
    void inFlightProcessingIsNotDispatchedTwice() {
        GmItemGrantService service = service();
        // 先由「另一个执行者」领走（状态 PROCESSING，租约未过期）。
        store.insert(GmItemCommand.accepted("cmd-1", "alice", 7L, "GM_GRANT", oneRow(), now.get()));
        assertTrue(store.claimForDispatch("cmd-1", now.get(), 60_000L));

        GmItemCommand current = service.dispatch("cmd-1");

        assertEquals(GmItemCommandStatus.PROCESSING, current.status());
        assertTrue(client.calls.isEmpty(), "别人在推进时不发第二次副作用");
    }

    @Test
    void expiredLeaseCanBeReclaimed() {
        GmItemGrantService service = service();
        store.insert(GmItemCommand.accepted("cmd-1", "alice", 7L, "GM_GRANT", oneRow(), now.get()));
        assertTrue(store.claimForDispatch("cmd-1", now.get(), 60_000L));

        now.addAndGet(60_001L);
        GmItemCommand committed = service.dispatch("cmd-1");

        assertEquals(GmItemCommandStatus.COMMITTED, committed.status());
        assertEquals(1, client.calls.size(), "租约过期后可以重新领取");
    }

    @Test
    void storeUnavailableRejectsBeforeAnyDispatch() {
        GmItemGrantService service = new GmItemGrantService(new UnavailableGmItemCommandStore(), client,
                rules, approvals, false, now::get, () -> "cmd-1", 60_000L);

        UserItemUnavailableException error = assertThrows(UserItemUnavailableException.class,
                () -> service.submit("alice", 7L, "GM_GRANT", oneRow()));

        assertEquals(UserItemUnavailableException.REASON_STORE_NOT_CONFIGURED, error.reason());
        assertTrue(client.calls.isEmpty(), "意图落不了盘就不允许派发");
    }

    @Test
    void peerNotConfiguredIsRejectedNotUnknown() {
        client.nextError = new UserItemUnavailableException(
                UserItemUnavailableException.REASON_NOT_CONFIGURED, "未配置 gm.item.peer.host", null);

        GmItemCommand command = service().submit("alice", 7L, "GM_GRANT", oneRow());

        assertEquals(GmItemCommandStatus.REJECTED, command.status(),
                "请求根本没发出去 = 确定没执行，不是「未定案」");
        assertEquals(UserItemUnavailableException.REASON_NOT_CONFIGURED, command.resultCode());
    }

    @Test
    void peerExecutionFailureIsUnknownNotRejected() {
        // 对端执行时抛了异常（PeerStatus.FAILED）：请求已经到达，可能已经执行。
        // 说成 REJECTED 会让人换 id 重发 → 重复发放。
        client.nextError = new UserItemUnavailableException(
                UserItemUnavailableException.REASON_PEER_FAILED, "对端执行发放时失败", null);

        GmItemCommand command = service().submit("alice", 7L, "GM_GRANT", oneRow());

        assertEquals(GmItemCommandStatus.UNKNOWN, command.status());
        assertEquals(UserItemUnavailableException.REASON_PEER_FAILED, command.resultCode());
    }

    @Test
    void invalidRequestNeverTouchesTheStore() {
        GmItemGrantService service = service();

        assertThrows(IllegalArgumentException.class,
                () -> service.submit("alice", 0L, "GM_GRANT", oneRow()));
        assertThrows(IllegalArgumentException.class,
                () -> service.submit("alice", 7L, "GM_GRANT", List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> service.submit("", 7L, "GM_GRANT", oneRow()));

        assertTrue(store.rows.isEmpty(), "非法命令不该留下任何行");
        assertTrue(client.calls.isEmpty());
    }

    @Test
    void unrecognizedOutcomeBecomesUnknown() {
        client.next = new GmItemGrantView("cmd-1", "SOMETHING_NEW", "X", "对端升级了？");

        GmItemCommand command = service().submit("alice", 7L, "GM_GRANT", oneRow());

        assertEquals(GmItemCommandStatus.UNKNOWN, command.status(),
                "不认识的结论既不能当成功（资产可能没到），也不能当拒绝（可能已执行）");
        assertEquals("UNRECOGNIZED_OUTCOME", command.resultCode());
    }

    @Test
    void dispatchingAnUnknownCommandFailsLoudly() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service().dispatch("nope"));
        assertTrue(error.getMessage().contains("nope"), error.getMessage());
    }

    @Test
    void findUnfinishedOnlyReturnsUnsettled() {
        GmItemGrantService service = service();
        service.submit("alice", 7L, "GM_GRANT", oneRow());

        assertTrue(service.findUnfinished(10).isEmpty(), "已提交的命令不是「待处理」");
    }

    @Test
    void approvalRequiredStopsBeforeDispatch() {
        rules.rules = List.of(new GmApprovalRule(1, "currency", null, 100L, false, true));
        GmItemGrantService service = new GmItemGrantService(store, client, rules, approvals, true,
                now::get, () -> "cmd-1", 60_000L);

        GmItemCommand pending = service.submit("alice", 7L, "GM_GRANT", oneRow());

        assertEquals(GmItemCommandStatus.ACCEPTED, pending.status(), "待审批：受理了但不派发");
        assertTrue(client.calls.isEmpty(), "未审批不能派发");
        assertEquals(GmItemApproval.Decision.PENDING,
                approvals.findLatest("cmd-1").orElseThrow().decision());

        GmApprovalException blocked = assertThrows(GmApprovalException.class, () -> service.dispatch("cmd-1"));
        assertEquals("APPROVAL_PENDING", blocked.reason());
        assertTrue(client.calls.isEmpty(), "重试同样被门禁拦住");
    }

    @Test
    void approvedWithMatchingDigestDispatches() {
        rules.rules = List.of(new GmApprovalRule(1, "currency", null, 100L, false, true));
        GmItemGrantService service = new GmItemGrantService(store, client, rules, approvals, true,
                now::get, () -> "cmd-1", 60_000L);
        service.submit("alice", 7L, "GM_GRANT", oneRow());
        String digest = store.rows.get("cmd-1").payloadDigest();
        approvals.insertFinal(new GmItemApproval(0L, "cmd-1", GmItemApproval.Decision.APPROVED, "cmd-1",
                "bob", digest, "rule 1", null, "ok", null, now.get(), now.get()));

        GmItemCommand committed = service.dispatch("cmd-1");

        assertEquals(GmItemCommandStatus.COMMITTED, committed.status());
        assertEquals(1, client.calls.size());
    }

    @Test
    void approvedButTamperedPayloadIsRejected() {
        rules.rules = List.of(new GmApprovalRule(1, "currency", null, 100L, false, true));
        GmItemGrantService service = new GmItemGrantService(store, client, rules, approvals, true,
                now::get, () -> "cmd-1", 60_000L);
        service.submit("alice", 7L, "GM_GRANT", oneRow());
        // 另一个载荷的批准摘要（例如批准的是 1 个，后来改成 500）。
        String otherDigest = GmItemCommand.digestOf(7L, "GM_GRANT", List.of(row("currency", 1, 1)));
        approvals.insertFinal(new GmItemApproval(0L, "cmd-1", GmItemApproval.Decision.APPROVED, "cmd-1",
                "bob", otherDigest, "rule 1", null, "ok", null, now.get(), now.get()));

        GmApprovalException error = assertThrows(GmApprovalException.class, () -> service.dispatch("cmd-1"));

        assertEquals(GmApprovalException.REASON_DIGEST_MISMATCH, error.reason());
        assertTrue(client.calls.isEmpty(), "摘要不一致绝不能派发");
    }

    @Test
    void deniedApprovalBlocksDispatch() {
        rules.rules = List.of(new GmApprovalRule(1, "currency", null, null, true, true));
        GmItemGrantService service = new GmItemGrantService(store, client, rules, approvals, true,
                now::get, () -> "cmd-1", 60_000L);
        service.submit("alice", 7L, "GM_GRANT", oneRow());
        String digest = store.rows.get("cmd-1").payloadDigest();
        approvals.insertFinal(new GmItemApproval(0L, "cmd-1", GmItemApproval.Decision.DENIED, "cmd-1",
                "bob", digest, "rule 1", null, "不行", null, now.get(), now.get()));

        GmApprovalException error = assertThrows(GmApprovalException.class, () -> service.dispatch("cmd-1"));

        assertEquals("APPROVAL_DENIED", error.reason());
        assertTrue(client.calls.isEmpty());
    }

    @Test
    void ruleStoreFailureFailsClosedBeforeAnythingIsStored() {
        GmApprovalRuleStore broken = new GmApprovalRuleStore() {
            @Override
            public List<GmApprovalRule> findAll() {
                throw new UserItemUnavailableException(
                        UserItemUnavailableException.REASON_STORE_NOT_CONFIGURED, "库不可达", null);
            }

            @Override
            public List<GmApprovalRule> replaceAll(List<GmApprovalRule.Draft> rules, String updatedBy,
                                                   long nowMs) {
                throw new UnsupportedOperationException("本用例不写规则");
            }
        };
        GmItemGrantService service = new GmItemGrantService(store, client, broken, approvals, false,
                now::get, () -> "cmd-1", 60_000L);

        assertThrows(UserItemUnavailableException.class,
                () -> service.submit("alice", 7L, "GM_GRANT", oneRow()));
        assertTrue(store.rows.isEmpty(), "读不出规则时不能落任何命令，更不能免审批放行");
        assertTrue(client.calls.isEmpty());
    }
}
