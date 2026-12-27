package com.zyd.game.gm.release;

import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 统一发布状态机的编排服务（M3 §3）：状态迁移校验、档位扩量、逆序回滚与全程审计。
 *
 * <p><b>职责边界</b>：本服务决定「应该切哪些目标（单元/分片）」并把状态与审计落盘；
 * 真正触发排空/切主（M1 的 {@code game_unit_lease} 时序与 {@code JdbcShardLeaseStore} 的 digest 交接）
 * 由控制面执行，当前尚未接入 —— 这里不伪造数据面已切换，只记录目标清单与逻辑代次。
 *
 * <p><b>档位</b>：CANARY 先切前 1–2 个目标；STEP 按 5% → 25% → 50% 逐档扩大（不足前档不回落）；
 * PROMOTE 全量；ROLLBACK 按已切顺序的逆序逐条写审计并清空已切清单。
 *
 * <p><b>审计</b>：每个动作都会追加汇总行（{@code unitOrShard="*"}），
 * 目标切换/回滚再追加逐目标明细行（{@code unit:<id>} / {@code shard:<key>}）。
 */
public final class ReleaseService {

    /** 发布组 / 旧组名的合法形态（与客户端、GM 一致）。 */
    public static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.-]{1,32}");

    /** 分片标识（{@code purpose/snapshotVersion/groupIndex}）的合法形态。 */
    public static final Pattern SHARD = Pattern.compile("[A-Za-z0-9_.:/-]{1,128}");

    private static final int MAX_TEXT = 128;

    private static final int MAX_REASON = 200;

    private static final int AUDIT_LIMIT = 200;

    private final FileReleaseStore store;

    private final Clock clock;

    public ReleaseService(FileReleaseStore store, Clock clock) {
        this.store = store;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    // ---------------------------------------------------------------- 读

    /** 全部发布记录（按 id 升序）。 */
    public List<ReleaseRecord> list() throws IOException {
        return store.list();
    }

    /** 发布详情：当前状态 + 可执行动作 + 审计流水（旧在前，最多 200 条）。 */
    public ReleaseDetail detail(long id) throws IOException {
        ReleaseRecord record = require(id);
        return new ReleaseDetail(record, record.stepPercent(), allowedActions(record),
                store.audit(id, AUDIT_LIMIT));
    }

    // ---------------------------------------------------------------- 写

    /** 创建发布（进入 PREPARE，可同时登记目标清单）。 */
    public ReleaseRecord create(String operator, CreateCommand command) throws IOException {
        String who = requireOperator(operator);
        if (command == null) {
            throw badRequest("BAD_INPUT：缺少发布参数");
        }
        String releaseGroup = requireGroup(command.releaseGroup(), "releaseGroup");
        String previousGroup = command.previousGroup() == null || command.previousGroup().isBlank()
                ? ReleaseRecord.DEFAULT_PREVIOUS_GROUP : requireGroup(command.previousGroup(), "previousGroup");
        if (releaseGroup.equals(previousGroup)) {
            throw badRequest("BAD_INPUT：releaseGroup 与 previousGroup 不能相同");
        }
        List<Integer> units = normalizeUnits(command.targetUnits());
        List<String> shards = normalizeShards(command.targetShards());
        for (ReleaseRecord existing : store.list()) {
            if (existing.releaseGroup().equals(releaseGroup) && !existing.state().terminal()) {
                throw conflict("DUPLICATE_RELEASE_GROUP：发布组 " + releaseGroup
                        + " 还有未结束的发布（id=" + existing.id() + "，state=" + existing.state() + "）");
            }
        }
        long now = clock.millis();
        String reason = trimReason(command.reason());
        long id = store.nextId();
        ReleaseRecord record = new ReleaseRecord(id, releaseGroup, previousGroup,
                limitText(command.build(), "build"), limitText(command.configVersion(), "configVersion"),
                limitText(command.minClientAsset(), "minClientAsset"),
                limitText(command.minClientVersion(), "minClientVersion"),
                ReleaseState.PREPARE, 0, units, shards, List.of(), List.of(), who, reason, 0,
                now, now);
        store.save(record);
        store.appendAudit(summary(now, record, ReleaseAuditAction.CREATE, previousGroup, releaseGroup, 0, who, reason));
        return record;
    }

    /** PREPARE 期间登记/覆盖目标单元与分片清单。 */
    public ReleaseRecord registerTargets(String operator, long id, TargetsCommand command) throws IOException {
        String who = requireOperator(operator);
        ReleaseRecord record = require(id);
        if (record.state() != ReleaseState.PREPARE) {
            throw conflict("ILLEGAL_TRANSITION：仅 PREPARE 状态可登记目标清单（当前 " + record.state() + "）");
        }
        if (command == null) {
            throw badRequest("BAD_INPUT：缺少目标清单");
        }
        List<Integer> units = normalizeUnits(command.units());
        List<String> shards = normalizeShards(command.shards());
        if (units.isEmpty() && shards.isEmpty()) {
            throw badRequest("BAD_INPUT：目标单元与分片不能都为空");
        }
        long now = clock.millis();
        String reason = trimReason(command.reason());
        ReleaseRecord updated = new ReleaseRecord(record.id(), record.releaseGroup(), record.previousGroup(),
                record.build(), record.configVersion(), record.minClientAsset(), record.minClientVersion(),
                record.state(), record.stepIndex(), units, shards, record.switchedUnits(), record.switchedShards(),
                who, reason, record.epoch(), record.createdAtMs(), now);
        store.save(updated);
        String targets = "units=" + units + ";shards=" + shards;
        store.appendAudit(new ReleaseAuditEntry(now, id, ReleaseAuditAction.REGISTER_TARGETS.name(), targets,
                record.previousGroup(), record.releaseGroup(), record.epoch(), record.epoch(), who, reason));
        return updated;
    }

    /** PREPARE → CANARY：切前 1–2 个目标。 */
    public ReleaseRecord startCanary(String operator, long id, String reason) throws IOException {
        String who = requireOperator(operator);
        ReleaseRecord record = require(id);
        requireAction(record, ReleaseAction.START_CANARY);
        requireTargets(record);
        return applySwitch(record, ReleaseAuditAction.START_CANARY,
                ReleaseStateMachine.canaryCount(record.targetUnits().size()),
                ReleaseStateMachine.canaryCount(record.targetShards().size()),
                ReleaseState.CANARY, 0, who, trimReason(reason));
    }

    /** CANARY → STEP（5%）或 STEP → 下一档（25% → 50%）。 */
    public ReleaseRecord step(String operator, long id, String reason) throws IOException {
        String who = requireOperator(operator);
        ReleaseRecord record = require(id);
        requireAction(record, ReleaseAction.STEP);
        if (record.state() == ReleaseState.STEP
                && record.stepIndex() >= ReleaseStateMachine.LAST_STEP_INDEX) {
            throw conflict("STEP_EXHAUSTED：已到 50% 档位，请执行 PROMOTE");
        }
        requireTargets(record);
        int nextStepIndex = record.state() == ReleaseState.CANARY ? 1 : record.stepIndex() + 1;
        int percent = ReleaseStateMachine.percentageForStep(nextStepIndex);
        int desiredUnits = Math.max(record.switchedUnits().size(),
                ReleaseStateMachine.targetCount(record.targetUnits().size(), percent));
        int desiredShards = Math.max(record.switchedShards().size(),
                ReleaseStateMachine.targetCount(record.targetShards().size(), percent));
        return applySwitch(record, ReleaseAuditAction.STEP, desiredUnits, desiredShards,
                ReleaseState.STEP, nextStepIndex, who, trimReason(reason));
    }

    /** STEP（最后一档）→ PROMOTE：全量切到新组。 */
    public ReleaseRecord promote(String operator, long id, String reason) throws IOException {
        String who = requireOperator(operator);
        ReleaseRecord record = require(id);
        requireAction(record, ReleaseAction.PROMOTE);
        if (record.stepIndex() < ReleaseStateMachine.LAST_STEP_INDEX) {
            throw conflict("STEP_LADDER_NOT_COMPLETE：需先完成 5%/25%/50% 三档再全量");
        }
        requireTargets(record);
        return applySwitch(record, ReleaseAuditAction.PROMOTE, record.targetUnits().size(),
                record.targetShards().size(), ReleaseState.PROMOTE, ReleaseStateMachine.PROMOTE_STEP_INDEX,
                who, trimReason(reason));
    }

    /** PROMOTE → DONE：观察窗结束，发布完成。 */
    public ReleaseRecord complete(String operator, long id, String reason) throws IOException {
        String who = requireOperator(operator);
        ReleaseRecord record = require(id);
        requireAction(record, ReleaseAction.COMPLETE);
        long now = clock.millis();
        String checkedReason = trimReason(reason);
        ReleaseRecord updated = new ReleaseRecord(record.id(), record.releaseGroup(), record.previousGroup(),
                record.build(), record.configVersion(), record.minClientAsset(), record.minClientVersion(),
                ReleaseState.DONE, record.stepIndex(), record.targetUnits(), record.targetShards(),
                record.switchedUnits(), record.switchedShards(), who, checkedReason, record.epoch(),
                record.createdAtMs(), now);
        store.save(updated);
        store.appendAudit(summary(now, updated, ReleaseAuditAction.COMPLETE, record.previousGroup(),
                record.releaseGroup(), record.epoch(), who, checkedReason));
        return updated;
    }

    /** CANARY / STEP / PROMOTE → ABORT：停止扩量（不自动回滚，原因必填）。 */
    public ReleaseRecord abort(String operator, long id, String reason) throws IOException {
        String who = requireOperator(operator);
        ReleaseRecord record = require(id);
        requireAction(record, ReleaseAction.ABORT);
        String checkedReason = requireReason(reason, "停止扩量");
        long now = clock.millis();
        ReleaseRecord updated = new ReleaseRecord(record.id(), record.releaseGroup(), record.previousGroup(),
                record.build(), record.configVersion(), record.minClientAsset(), record.minClientVersion(),
                ReleaseState.ABORT, record.stepIndex(), record.targetUnits(), record.targetShards(),
                record.switchedUnits(), record.switchedShards(), who, checkedReason, record.epoch(),
                record.createdAtMs(), now);
        store.save(updated);
        store.appendAudit(summary(now, updated, ReleaseAuditAction.ABORT, record.previousGroup(),
                record.releaseGroup(), record.epoch(), who, checkedReason));
        return updated;
    }

    /** ROLLBACK：按已切目标逆序指回旧组（原因必填），每个目标 +1 逻辑代次。 */
    public ReleaseRecord rollback(String operator, long id, String reason) throws IOException {
        String who = requireOperator(operator);
        ReleaseRecord record = require(id);
        requireAction(record, ReleaseAction.ROLLBACK);
        String checkedReason = requireReason(reason, "回滚");
        long now = clock.millis();
        long epoch = record.epoch();
        List<ReleaseAuditEntry> entries = new ArrayList<>();
        entries.add(summary(now, record, ReleaseAuditAction.ROLLBACK, record.releaseGroup(),
                record.previousGroup(), epoch, who, checkedReason));
        List<Integer> units = new ArrayList<>(record.switchedUnits());
        Collections.reverse(units);
        for (Integer unit : units) {
            epoch++;
            entries.add(new ReleaseAuditEntry(now, record.id(), ReleaseAuditAction.ROLLBACK.name(),
                    "unit:" + unit, record.releaseGroup(), record.previousGroup(), epoch - 1, epoch,
                    who, checkedReason));
        }
        List<String> shards = new ArrayList<>(record.switchedShards());
        Collections.reverse(shards);
        for (String shard : shards) {
            epoch++;
            entries.add(new ReleaseAuditEntry(now, record.id(), ReleaseAuditAction.ROLLBACK.name(),
                    "shard:" + shard, record.releaseGroup(), record.previousGroup(), epoch - 1, epoch,
                    who, checkedReason));
        }
        ReleaseRecord updated = new ReleaseRecord(record.id(), record.releaseGroup(), record.previousGroup(),
                record.build(), record.configVersion(), record.minClientAsset(), record.minClientVersion(),
                ReleaseState.ROLLBACK, record.stepIndex(), record.targetUnits(), record.targetShards(),
                List.of(), List.of(), who, checkedReason, epoch, record.createdAtMs(), now);
        store.save(updated);
        appendAll(entries);
        return updated;
    }

    /**
     * 紧急强切（FORCE_HANDOFF）：跳过常规排空时序，要求二次确认 + 必填原因。
     *
     * <p>只允许在扩量进行中（CANARY/STEP/PROMOTE）执行；记录一条强制切换审计并 +1 逻辑代次。
     * 目标若在已登记清单里且尚未切换，会同时计入已切清单。
     */
    public ReleaseRecord forceHandoff(String operator, long id, Integer unitId, String shard, String reason,
                                      boolean confirm) throws IOException {
        String who = requireOperator(operator);
        ReleaseRecord record = require(id);
        if (record.state() != ReleaseState.CANARY && record.state() != ReleaseState.STEP
                && record.state() != ReleaseState.PROMOTE) {
            throw conflict("ILLEGAL_TRANSITION：当前状态 " + record.state() + " 不允许紧急强切");
        }
        if (!confirm) {
            throw badRequest("CONFIRM_REQUIRED：紧急强切需二次确认（confirm=true）");
        }
        String checkedReason = requireReason(reason, "紧急强切");
        String target;
        List<Integer> switchedUnits = new ArrayList<>(record.switchedUnits());
        List<String> switchedShards = new ArrayList<>(record.switchedShards());
        if (unitId != null) {
            if (unitId <= 0) {
                throw badRequest("BAD_INPUT：unitId 必须是正整数");
            }
            target = "unit:" + unitId;
            if (record.targetUnits().contains(unitId) && !switchedUnits.contains(unitId)) {
                switchedUnits.add(unitId);
            }
        } else {
            String checkedShard = shard == null ? "" : shard.trim();
            if (!SHARD.matcher(checkedShard).matches()) {
                throw badRequest("BAD_INPUT：unitId 与 shard 必填其一（shard 形态 [A-Za-z0-9_.:/-]{1,128}）");
            }
            target = "shard:" + checkedShard;
            if (record.targetShards().contains(checkedShard) && !switchedShards.contains(checkedShard)) {
                switchedShards.add(checkedShard);
            }
        }
        long now = clock.millis();
        long epoch = record.epoch() + 1;
        ReleaseRecord updated = new ReleaseRecord(record.id(), record.releaseGroup(), record.previousGroup(),
                record.build(), record.configVersion(), record.minClientAsset(), record.minClientVersion(),
                record.state(), record.stepIndex(), record.targetUnits(), record.targetShards(),
                switchedUnits, switchedShards, who, checkedReason, epoch, record.createdAtMs(), now);
        store.save(updated);
        store.appendAudit(new ReleaseAuditEntry(now, id, ReleaseAuditAction.FORCE_HANDOFF.name(), target,
                record.previousGroup(), record.releaseGroup(), epoch - 1, epoch, who, checkedReason));
        return updated;
    }

    // ---------------------------------------------------------------- 内部

    private ReleaseRecord applySwitch(ReleaseRecord record, ReleaseAuditAction action, int desiredUnits,
                                      int desiredShards, ReleaseState newState, int newStepIndex,
                                      String operator, String reason) throws IOException {
        long now = clock.millis();
        long epoch = record.epoch();
        List<ReleaseAuditEntry> entries = new ArrayList<>();
        entries.add(summary(now, record, action, record.previousGroup(), record.releaseGroup(), epoch,
                operator, reason));
        List<Integer> switchedUnits = new ArrayList<>(record.switchedUnits());
        for (Integer unit : record.targetUnits()) {
            if (switchedUnits.size() >= desiredUnits) {
                break;
            }
            if (switchedUnits.contains(unit)) {
                continue;
            }
            epoch++;
            switchedUnits.add(unit);
            entries.add(new ReleaseAuditEntry(now, record.id(), action.name(), "unit:" + unit,
                    record.previousGroup(), record.releaseGroup(), epoch - 1, epoch, operator, reason));
        }
        List<String> switchedShards = new ArrayList<>(record.switchedShards());
        for (String shard : record.targetShards()) {
            if (switchedShards.size() >= desiredShards) {
                break;
            }
            if (switchedShards.contains(shard)) {
                continue;
            }
            epoch++;
            switchedShards.add(shard);
            entries.add(new ReleaseAuditEntry(now, record.id(), action.name(), "shard:" + shard,
                    record.previousGroup(), record.releaseGroup(), epoch - 1, epoch, operator, reason));
        }
        ReleaseRecord updated = new ReleaseRecord(record.id(), record.releaseGroup(), record.previousGroup(),
                record.build(), record.configVersion(), record.minClientAsset(), record.minClientVersion(),
                newState, newStepIndex, record.targetUnits(), record.targetShards(), switchedUnits,
                switchedShards, operator, reason, epoch, record.createdAtMs(), now);
        store.save(updated);
        appendAll(entries);
        return updated;
    }

    private void appendAll(List<ReleaseAuditEntry> entries) throws IOException {
        for (ReleaseAuditEntry entry : entries) {
            store.appendAudit(entry);
        }
    }

    private static ReleaseAuditEntry summary(long now, ReleaseRecord record, ReleaseAuditAction action,
                                             String fromOwner, String toOwner, long epoch, String operator,
                                             String reason) {
        return new ReleaseAuditEntry(now, record.id(), action.name(), "*", fromOwner, toOwner, epoch, epoch,
                operator, reason);
    }

    private ReleaseRecord require(long id) throws IOException {
        return store.find(id).orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "NOT_FOUND：发布 " + id + " 不存在"));
    }

    private static void requireAction(ReleaseRecord record, ReleaseAction action) {
        try {
            ReleaseStateMachine.next(record.state(), action);
        } catch (ReleaseTransitionException e) {
            throw conflict("ILLEGAL_TRANSITION：" + e.getMessage());
        }
    }

    private static void requireTargets(ReleaseRecord record) {
        if (record.targetUnits().isEmpty() && record.targetShards().isEmpty()) {
            throw badRequest("TARGETS_EMPTY：PREPARE 阶段未登记目标单元/分片");
        }
    }

    private static List<String> allowedActions(ReleaseRecord record) {
        List<String> actions = new ArrayList<>();
        ReleaseState state = record.state();
        boolean hasTargets = !record.targetUnits().isEmpty() || !record.targetShards().isEmpty();
        if (ReleaseStateMachine.allows(state, ReleaseAction.START_CANARY) && hasTargets) {
            actions.add(ReleaseAction.START_CANARY.name());
        }
        if (ReleaseStateMachine.allows(state, ReleaseAction.STEP) && hasTargets
                && !(state == ReleaseState.STEP
                && record.stepIndex() >= ReleaseStateMachine.LAST_STEP_INDEX)) {
            actions.add(ReleaseAction.STEP.name());
        }
        if (ReleaseStateMachine.allows(state, ReleaseAction.PROMOTE)
                && record.stepIndex() >= ReleaseStateMachine.LAST_STEP_INDEX) {
            actions.add(ReleaseAction.PROMOTE.name());
        }
        if (ReleaseStateMachine.allows(state, ReleaseAction.COMPLETE)) {
            actions.add(ReleaseAction.COMPLETE.name());
        }
        if (ReleaseStateMachine.allows(state, ReleaseAction.ABORT)) {
            actions.add(ReleaseAction.ABORT.name());
        }
        if (ReleaseStateMachine.allows(state, ReleaseAction.ROLLBACK)) {
            actions.add(ReleaseAction.ROLLBACK.name());
        }
        if (state == ReleaseState.CANARY || state == ReleaseState.STEP || state == ReleaseState.PROMOTE) {
            actions.add("FORCE_HANDOFF");
        }
        return List.copyOf(actions);
    }

    private static String requireOperator(String operator) {
        if (operator == null || operator.isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "必须由已认证的操作员发起");
        }
        return operator.trim();
    }

    private static String requireGroup(String raw, String field) {
        String value = raw == null ? "" : raw.trim();
        if (!NAME.matcher(value).matches()) {
            throw badRequest("BAD_INPUT：" + field + " 只允许 [A-Za-z0-9_.-]{1,32}");
        }
        return value;
    }

    private static String limitText(String raw, String field) {
        String value = raw == null ? "" : raw.trim();
        if (value.length() > MAX_TEXT) {
            throw badRequest("BAD_INPUT：" + field + " 长度不能超过 " + MAX_TEXT);
        }
        return value;
    }

    private static String trimReason(String reason) {
        String value = reason == null ? "" : reason.trim();
        return value.length() <= MAX_REASON ? value : value.substring(0, MAX_REASON);
    }

    private static String requireReason(String reason, String what) {
        String value = trimReason(reason);
        if (value.isEmpty()) {
            throw badRequest("REASON_REQUIRED：" + what + "必须填写原因");
        }
        return value;
    }

    private static List<Integer> normalizeUnits(List<Integer> units) {
        if (units == null) {
            return List.of();
        }
        LinkedHashSet<Integer> set = new LinkedHashSet<>();
        for (Integer unit : units) {
            if (unit == null || unit <= 0) {
                throw badRequest("BAD_INPUT：单元 id 必须是正整数");
            }
            set.add(unit);
        }
        return List.copyOf(set);
    }

    private static List<String> normalizeShards(List<String> shards) {
        if (shards == null) {
            return List.of();
        }
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String shard : shards) {
            String value = shard == null ? "" : shard.trim();
            if (!SHARD.matcher(value).matches()) {
                throw badRequest("BAD_INPUT：分片标识只允许 [A-Za-z0-9_.:/-]{1,128}");
            }
            set.add(value);
        }
        return List.copyOf(set);
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }

    /** 创建发布的参数。 */
    public record CreateCommand(String releaseGroup, String previousGroup, String build, String configVersion,
                                String minClientAsset, String minClientVersion, List<Integer> targetUnits,
                                List<String> targetShards, String reason) {
    }

    /** 登记目标清单的参数。 */
    public record TargetsCommand(List<Integer> units, List<String> shards, String reason) {
    }

    /**
     * 发布详情视图。
     *
     * @param release        当前发布记录
     * @param stepPercent    当前档位占比（0/5/25/50/100）
     * @param allowedActions 当前状态下允许的动作（含 FORCE_HANDOFF 时需二次确认）
     * @param audit          审计流水（旧在前）
     */
    public record ReleaseDetail(ReleaseRecord release, int stepPercent, List<String> allowedActions,
                                List<ReleaseAuditEntry> audit) {
    }
}
