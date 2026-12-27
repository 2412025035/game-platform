package com.zyd.game.gm.release;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 统一发布状态机（M3 §3）的确定性测试：全路径、档位、非法跃迁、回滚逆序、持久化与审计。
 */
class ReleaseStateMachineTest {

    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(1_000L), ZoneOffset.UTC);

    private static final String GROUP = "r-2026-12-27";

    @TempDir
    Path root;

    private FileReleaseStore store() {
        return new FileReleaseStore(root.resolve("release"));
    }

    private ReleaseService service() {
        return new ReleaseService(store(), CLOCK);
    }

    private ReleaseService service(FileReleaseStore store) {
        return new ReleaseService(store, CLOCK);
    }

    private static List<Integer> units(int from, int count) {
        return IntStream.range(from, from + count).boxed().toList();
    }

    private static List<String> shards(int count) {
        List<String> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add("warzone/1/" + i);
        }
        return list;
    }

    private static ReleaseService.CreateCommand createCommand(int unitCount, int shardCount) {
        return new ReleaseService.CreateCommand(GROUP, "default", "build-2", "cfg-7", "", "",
                units(101, unitCount), shards(shardCount), "发布新组");
    }

    @FunctionalInterface
    private interface Action {
        void run() throws IOException;
    }

    private static void assertStatus(HttpStatus expected, String fragment, Action action) {
        ResponseStatusException error = assertThrows(ResponseStatusException.class, action::run);
        assertEquals(expected, error.getStatusCode(), "状态码");
        assertTrue(error.getReason() != null && error.getReason().contains(fragment),
                "原因应包含 " + fragment + "，实际 " + error.getReason());
    }

    // ---------------------------------------------------------------- 迁移规则

    @Test
    void stateMachineAllowsOnlyDeclaredTransitions() {
        assertEquals(ReleaseState.CANARY, ReleaseStateMachine.next(ReleaseState.PREPARE, ReleaseAction.START_CANARY));
        assertEquals(ReleaseState.STEP, ReleaseStateMachine.next(ReleaseState.CANARY, ReleaseAction.STEP));
        assertEquals(ReleaseState.STEP, ReleaseStateMachine.next(ReleaseState.STEP, ReleaseAction.STEP));
        assertEquals(ReleaseState.PROMOTE, ReleaseStateMachine.next(ReleaseState.STEP, ReleaseAction.PROMOTE));
        assertEquals(ReleaseState.DONE, ReleaseStateMachine.next(ReleaseState.PROMOTE, ReleaseAction.COMPLETE));
        assertEquals(ReleaseState.ABORT, ReleaseStateMachine.next(ReleaseState.CANARY, ReleaseAction.ABORT));
        assertEquals(ReleaseState.ABORT, ReleaseStateMachine.next(ReleaseState.STEP, ReleaseAction.ABORT));
        assertEquals(ReleaseState.ABORT, ReleaseStateMachine.next(ReleaseState.PROMOTE, ReleaseAction.ABORT));
        assertEquals(ReleaseState.ROLLBACK, ReleaseStateMachine.next(ReleaseState.PREPARE, ReleaseAction.ROLLBACK));
        assertEquals(ReleaseState.ROLLBACK, ReleaseStateMachine.next(ReleaseState.CANARY, ReleaseAction.ROLLBACK));
        assertEquals(ReleaseState.ROLLBACK, ReleaseStateMachine.next(ReleaseState.STEP, ReleaseAction.ROLLBACK));
        assertEquals(ReleaseState.ROLLBACK, ReleaseStateMachine.next(ReleaseState.PROMOTE, ReleaseAction.ROLLBACK));
        assertEquals(ReleaseState.ROLLBACK, ReleaseStateMachine.next(ReleaseState.ABORT, ReleaseAction.ROLLBACK));

        assertThrows(ReleaseTransitionException.class,
                () -> ReleaseStateMachine.next(ReleaseState.PREPARE, ReleaseAction.STEP));
        assertThrows(ReleaseTransitionException.class,
                () -> ReleaseStateMachine.next(ReleaseState.PREPARE, ReleaseAction.PROMOTE));
        assertThrows(ReleaseTransitionException.class,
                () -> ReleaseStateMachine.next(ReleaseState.PREPARE, ReleaseAction.ABORT));
        assertThrows(ReleaseTransitionException.class,
                () -> ReleaseStateMachine.next(ReleaseState.DONE, ReleaseAction.ROLLBACK));
        assertThrows(ReleaseTransitionException.class,
                () -> ReleaseStateMachine.next(ReleaseState.ROLLBACK, ReleaseAction.ROLLBACK));
        assertTrue(ReleaseState.DONE.terminal());
        assertTrue(ReleaseState.ROLLBACK.terminal());
        assertFalse(ReleaseState.ABORT.terminal());
    }

    @Test
    void stepLadderPercentagesAndTargetCounts() {
        assertEquals(0, ReleaseStateMachine.percentageForStep(0));
        assertEquals(5, ReleaseStateMachine.percentageForStep(1));
        assertEquals(25, ReleaseStateMachine.percentageForStep(2));
        assertEquals(50, ReleaseStateMachine.percentageForStep(3));
        assertEquals(100, ReleaseStateMachine.percentageForStep(4));
        assertEquals(0, ReleaseStateMachine.percentageForStep(5));

        assertEquals(0, ReleaseStateMachine.targetCount(0, 5));
        assertEquals(1, ReleaseStateMachine.targetCount(10, 5));
        assertEquals(3, ReleaseStateMachine.targetCount(10, 25));
        assertEquals(5, ReleaseStateMachine.targetCount(10, 50));
        assertEquals(1, ReleaseStateMachine.targetCount(1, 5));
        assertEquals(0, ReleaseStateMachine.canaryCount(0));
        assertEquals(1, ReleaseStateMachine.canaryCount(1));
        assertEquals(2, ReleaseStateMachine.canaryCount(10));
    }

    // ---------------------------------------------------------------- 全路径与档位

    @Test
    void fullPathPrepareCanaryStepPromoteDone() throws IOException {
        ReleaseService service = service();
        ReleaseRecord created = service.create("alice", createCommand(10, 2));
        assertEquals(ReleaseState.PREPARE, created.state());
        assertEquals(0, created.stepIndex());
        assertEquals(0, created.stepPercent());
        List<String> initialActions = service.detail(created.id()).allowedActions();
        assertTrue(initialActions.contains("START_CANARY"));
        assertTrue(initialActions.contains("ROLLBACK"));
        assertFalse(initialActions.contains("PROMOTE"));
        assertFalse(initialActions.contains("ABORT"));

        // CANARY：前 2 个单元 + 前 2 个分片
        ReleaseRecord canary = service.startCanary("alice", created.id(), "首档");
        assertEquals(ReleaseState.CANARY, canary.state());
        assertEquals(List.of(101, 102), canary.switchedUnits());
        assertEquals(List.of("warzone/1/0", "warzone/1/1"), canary.switchedShards());
        assertEquals(4, canary.epoch(), "2 个单元 + 2 个分片各 +1 逻辑代次");
        List<ReleaseAuditEntry> canaryAudit = store().audit(created.id(), 100);
        assertEquals(6, canaryAudit.size(), "CREATE 1 + START_CANARY 汇总 1 + 4 个目标明细");
        assertEquals(ReleaseAuditAction.START_CANARY.name(), canaryAudit.get(1).action());
        assertEquals("*", canaryAudit.get(1).unitOrShard());
        assertEquals("unit:101", canaryAudit.get(2).unitOrShard());
        assertEquals("default", canaryAudit.get(2).fromOwner());
        assertEquals(GROUP, canaryAudit.get(2).toOwner());
        assertEquals(3, canaryAudit.get(4).toEpoch());

        // STEP 一档：5%（10 × 5% = 1，但不小于已切的 2）
        ReleaseRecord step1 = service.step("alice", created.id(), "5%");
        assertEquals(ReleaseState.STEP, step1.state());
        assertEquals(1, step1.stepIndex());
        assertEquals(5, step1.stepPercent());
        assertEquals(2, step1.switchedUnits().size());

        // STEP 二档：25%（ceil(2.5) = 3）
        ReleaseRecord step2 = service.step("alice", created.id(), "25%");
        assertEquals(2, step2.stepIndex());
        assertEquals(25, step2.stepPercent());
        assertEquals(List.of(101, 102, 103), step2.switchedUnits());
        assertTrue(service.detail(created.id()).allowedActions().contains("STEP"));
        assertFalse(service.detail(created.id()).allowedActions().contains("PROMOTE"));

        // STEP 三档：50%（5 个单元）
        ReleaseRecord step3 = service.step("alice", created.id(), "50%");
        assertEquals(3, step3.stepIndex());
        assertEquals(50, step3.stepPercent());
        assertEquals(List.of(101, 102, 103, 104, 105), step3.switchedUnits());
        assertFalse(service.detail(created.id()).allowedActions().contains("STEP"));
        assertTrue(service.detail(created.id()).allowedActions().contains("PROMOTE"));
        assertStatus(HttpStatus.CONFLICT, "STEP_EXHAUSTED",
                () -> service.step("alice", created.id(), "再扩一档"));

        // PROMOTE：全量
        ReleaseRecord promoted = service.promote("alice", created.id(), "全量");
        assertEquals(ReleaseState.PROMOTE, promoted.state());
        assertEquals(4, promoted.stepIndex());
        assertEquals(100, promoted.stepPercent());
        assertEquals(units(101, 10), promoted.switchedUnits());
        assertEquals(2, promoted.switchedShards().size());
        assertEquals(List.of("COMPLETE", "ABORT", "ROLLBACK", "FORCE_HANDOFF"),
                service.detail(created.id()).allowedActions());

        // DONE：终态
        ReleaseRecord done = service.complete("alice", created.id(), "观察窗结束");
        assertEquals(ReleaseState.DONE, done.state());
        assertTrue(done.terminal());
        assertTrue(service.detail(created.id()).allowedActions().isEmpty());
        assertStatus(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION",
                () -> service.rollback("alice", created.id(), "终态不允许回滚"));
        assertStatus(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION",
                () -> service.abort("alice", created.id(), "终态不允许停止"));
    }

    @Test
    void illegalTransitionsAreRejectedAtEveryStage() throws IOException {
        ReleaseService service = service();
        ReleaseRecord created = service.create("alice", createCommand(10, 0));
        long id = created.id();
        assertStatus(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION", () -> service.step("alice", id, ""));
        assertStatus(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION", () -> service.promote("alice", id, ""));
        assertStatus(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION", () -> service.complete("alice", id, ""));
        assertStatus(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION", () -> service.abort("alice", id, "偷跑"));

        service.startCanary("alice", id, "首档");
        assertStatus(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION", () -> service.promote("alice", id, ""));
        assertStatus(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION", () -> service.complete("alice", id, ""));

        service.step("alice", id, "5%");
        assertStatus(HttpStatus.CONFLICT, "STEP_LADDER_NOT_COMPLETE", () -> service.promote("alice", id, ""));
        assertStatus(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION", () -> service.complete("alice", id, ""));
    }

    // ---------------------------------------------------------------- 停止与回滚

    @Test
    void abortStopsExpansionThenRollbackReversesSwitchedTargets() throws IOException {
        ReleaseService service = service();
        long id = service.create("alice", createCommand(10, 2)).id();
        service.startCanary("alice", id, "首档");
        service.step("alice", id, "5%");
        ReleaseRecord step2 = service.step("alice", id, "25%");
        assertEquals(List.of(101, 102, 103), step2.switchedUnits());
        assertEquals(List.of("warzone/1/0", "warzone/1/1"), step2.switchedShards());
        assertEquals(5, step2.epoch());

        assertStatus(HttpStatus.BAD_REQUEST, "REASON_REQUIRED", () -> service.abort("alice", id, "  "));
        ReleaseRecord aborted = service.abort("alice", id, "错误率超阈值");
        assertEquals(ReleaseState.ABORT, aborted.state());
        assertEquals(List.of(101, 102, 103), aborted.switchedUnits(), "停止扩量不改变已切目标");
        assertEquals(List.of("ROLLBACK"), service.detail(id).allowedActions());
        assertStatus(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION",
                () -> service.forceHandoff("alice", id, 105, null, "强切", true));

        assertStatus(HttpStatus.BAD_REQUEST, "REASON_REQUIRED", () -> service.rollback("alice", id, ""));
        ReleaseRecord rolledBack = service.rollback("bob", id, "回退到旧组");
        assertEquals(ReleaseState.ROLLBACK, rolledBack.state());
        assertTrue(rolledBack.terminal());
        assertTrue(rolledBack.switchedUnits().isEmpty());
        assertTrue(rolledBack.switchedShards().isEmpty());
        assertEquals(10, rolledBack.epoch(), "5 个已切目标逆序回滚各 +1");

        List<ReleaseAuditEntry> details = store().audit(id, 200).stream()
                .filter(entry -> entry.action().equals(ReleaseAuditAction.ROLLBACK.name()))
                .filter(entry -> !entry.unitOrShard().equals("*"))
                .toList();
        assertEquals(List.of("unit:103", "unit:102", "unit:101", "shard:warzone/1/1", "shard:warzone/1/0"),
                details.stream().map(ReleaseAuditEntry::unitOrShard).toList());
        for (ReleaseAuditEntry entry : details) {
            assertEquals(GROUP, entry.fromOwner());
            assertEquals("default", entry.toOwner());
            assertEquals("bob", entry.operator());
            assertEquals("回退到旧组", entry.reason());
            assertEquals(entry.fromEpoch() + 1, entry.toEpoch());
        }
        assertTrue(store().audit(id, 200).stream()
                .anyMatch(entry -> entry.action().equals(ReleaseAuditAction.ROLLBACK.name())
                        && entry.unitOrShard().equals("*")));
        assertStatus(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION", () -> service.rollback("bob", id, "二次回滚"));
    }

    @Test
    void rollbackFromPrepareCancelsWithoutSwitching() throws IOException {
        ReleaseService service = service();
        ReleaseRecord created = service.create("alice", new ReleaseService.CreateCommand(GROUP, "default",
                "build-2", "cfg-7", "", "", List.of(), List.of(), "先建空发布"));
        assertStatus(HttpStatus.BAD_REQUEST, "TARGETS_EMPTY", () -> service.startCanary("alice", created.id(), ""));

        ReleaseRecord rolledBack = service.rollback("alice", created.id(), "取消本次发布");
        assertEquals(ReleaseState.ROLLBACK, rolledBack.state());
        assertTrue(rolledBack.switchedUnits().isEmpty());
        List<ReleaseAuditEntry> audit = store().audit(created.id(), 200);
        assertEquals(2, audit.size(), "CREATE + ROLLBACK 汇总行");
        assertEquals(ReleaseAuditAction.ROLLBACK.name(), audit.get(1).action());
        assertEquals(GROUP, audit.get(1).fromOwner());
        assertEquals("default", audit.get(1).toOwner());
    }

    // ---------------------------------------------------------------- 登记与校验

    @Test
    void targetsCanBeRegisteredOnlyInPrepareAndAreNormalized() throws IOException {
        ReleaseService service = service();
        ReleaseRecord created = service.create("alice", new ReleaseService.CreateCommand(GROUP, "",
                "build-2", "cfg-7", "b-shell-9", "1.2.0", List.of(), List.of(), ""));
        assertEquals("default", created.previousGroup());
        assertEquals("b-shell-9", created.minClientAsset());

        ReleaseRecord registered = service.registerTargets("alice", created.id(),
                new ReleaseService.TargetsCommand(List.of(105, 103, 105), List.of("warzone/1/0", "warzone/1/0"),
                        "登记清单"));
        assertEquals(List.of(105, 103), registered.targetUnits());
        assertEquals(List.of("warzone/1/0"), registered.targetShards());
        assertTrue(service.detail(created.id()).allowedActions().contains("START_CANARY"));
        assertStatus(HttpStatus.BAD_REQUEST, "BAD_INPUT", () -> service.registerTargets("alice",
                created.id(), new ReleaseService.TargetsCommand(List.of(0), List.of(), "")));

        service.startCanary("alice", created.id(), "首档");
        assertStatus(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION", () -> service.registerTargets("alice",
                created.id(), new ReleaseService.TargetsCommand(List.of(106), List.of(), "")));
        assertStatus(HttpStatus.BAD_REQUEST, "BAD_INPUT", () -> service.create("alice",
                new ReleaseService.CreateCommand("bad group!", "default", "", "", "", "", List.of(1),
                        List.of(), "")));
        assertStatus(HttpStatus.BAD_REQUEST, "BAD_INPUT", () -> service.create("alice",
                new ReleaseService.CreateCommand(GROUP, GROUP, "", "", "", "", List.of(1), List.of(), "")));
        assertStatus(HttpStatus.CONFLICT, "DUPLICATE_RELEASE_GROUP", () -> service.create("alice",
                new ReleaseService.CreateCommand(GROUP, "default", "", "", "", "", List.of(1), List.of(), "")));
    }

    // ---------------------------------------------------------------- 持久化与审计

    @Test
    void stateAndAuditPersistAcrossStoreInstances() throws IOException {
        ReleaseService first = service();
        ReleaseRecord created = first.create("alice", createCommand(10, 2));
        first.startCanary("bob", created.id(), "首档");
        first.step("carol", created.id(), "5%");

        // 新进程等价物：同一个目录、全新的 store/service 实例
        FileReleaseStore reopened = store();
        ReleaseService second = service(reopened);
        List<ReleaseRecord> records = second.list();
        assertEquals(1, records.size());
        ReleaseRecord persisted = records.get(0);
        assertEquals(ReleaseState.STEP, persisted.state());
        assertEquals(1, persisted.stepIndex());
        assertEquals(List.of(101, 102), persisted.switchedUnits());
        assertEquals("carol", persisted.operator());

        List<ReleaseAuditEntry> audit = reopened.audit(created.id(), 200);
        assertEquals(List.of("alice", "bob", "carol"),
                audit.stream().filter(entry -> entry.unitOrShard().equals("*"))
                        .map(ReleaseAuditEntry::operator).toList());
        assertEquals(List.of(ReleaseAuditAction.CREATE.name(), ReleaseAuditAction.START_CANARY.name(),
                ReleaseAuditAction.STEP.name()), audit.stream()
                .filter(entry -> entry.unitOrShard().equals("*"))
                .map(ReleaseAuditEntry::action).toList());

        // 重启后可续跑：继续扩量不受影响
        ReleaseRecord step2 = second.step("dave", created.id(), "25%");
        assertEquals(List.of(101, 102, 103), step2.switchedUnits());
    }

    // ---------------------------------------------------------------- 紧急强切

    @Test
    void forceHandoffRequiresConfirmationReasonAndRecordsOperator() throws IOException {
        ReleaseService service = service();
        long id = service.create("alice", createCommand(10, 1)).id();
        assertStatus(HttpStatus.CONFLICT, "ILLEGAL_TRANSITION",
                () -> service.forceHandoff("alice", id, 105, null, "强切", true));
        service.startCanary("alice", id, "首档");
        long beforeEpoch = service.detail(id).release().epoch();

        assertStatus(HttpStatus.BAD_REQUEST, "CONFIRM_REQUIRED",
                () -> service.forceHandoff("alice", id, 105, null, "强切", false));
        assertStatus(HttpStatus.BAD_REQUEST, "REASON_REQUIRED",
                () -> service.forceHandoff("alice", id, 105, null, " ", true));
        assertStatus(HttpStatus.BAD_REQUEST, "BAD_INPUT",
                () -> service.forceHandoff("alice", id, null, " ", "强切", true));

        ReleaseRecord forced = service.forceHandoff("alice", id, 105, null, "新组不兼容，紧急强切", true);
        assertEquals(ReleaseState.CANARY, forced.state(), "紧急强切不改变发布状态");
        assertEquals(beforeEpoch + 1, forced.epoch());
        assertTrue(forced.switchedUnits().contains(105), "已登记且未切的目标计入已切清单");
        List<ReleaseAuditEntry> audit = store().audit(id, 200);
        ReleaseAuditEntry last = audit.get(audit.size() - 1);
        assertEquals(ReleaseAuditAction.FORCE_HANDOFF.name(), last.action());
        assertEquals("unit:105", last.unitOrShard());
        assertEquals("alice", last.operator());
        assertEquals("新组不兼容，紧急强切", last.reason());
        assertEquals("default", last.fromOwner());
        assertEquals(GROUP, last.toOwner());

        // 分片强切同样留痕
        ReleaseRecord shardForced = service.forceHandoff("bob", id, null, "warzone/1/0", "分片强切", true);
        assertEquals(beforeEpoch + 2, shardForced.epoch());
        assertTrue(shardForced.switchedShards().contains("warzone/1/0"));
        ReleaseAuditEntry lastShard = store().audit(id, 200).get(store().audit(id, 200).size() - 1);
        assertEquals("shard:warzone/1/0", lastShard.unitOrShard());
        assertEquals("bob", lastShard.operator());
    }

    @Test
    void missingReleaseAndBlankOperatorAreRejected() {
        ReleaseService service = service();
        assertStatus(HttpStatus.NOT_FOUND, "NOT_FOUND", () -> service.detail(999L));
        assertStatus(HttpStatus.FORBIDDEN, "操作员", () -> service.create("  ", createCommand(1, 0)));
    }
}
