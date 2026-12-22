package com.zyd.game.gm.user;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 受理状态机用例的共用替身（服务用例与控制器用例都从这里取）。
 *
 * <p>{@link FakeStore} 的语义刻意对齐 {@link JdbcGmItemCommandStore} 的三条语句：
 * 「可派发」= {@code ACCEPTED} / {@code UNKNOWN} / 租约过期的 {@code PROCESSING}，
 * 领取后 {@code AttemptCount} +1。替身与真实现分歧的话，用例会给出偏乐观的结论。
 */
final class GmItemCommandTestSupport {

    private GmItemCommandTestSupport() {
    }

    static GmItemCommand.Row row(String type, int defineId, long amount) {
        return new GmItemCommand.Row(type, defineId, amount);
    }

    static List<GmItemCommand.Row> oneRow() {
        return List.of(row("currency", 1, 500));
    }

    /** 内存存储。 */
    static final class FakeStore implements GmItemCommandStore {

        final Map<String, GmItemCommand> rows = new LinkedHashMap<>();

        final Map<String, Long> dispatchedAt = new LinkedHashMap<>();

        final List<String> log = new ArrayList<>();

        @Override
        public synchronized Optional<GmItemCommand> find(String commandId) {
            return Optional.ofNullable(rows.get(commandId));
        }

        @Override
        public synchronized void insert(GmItemCommand command) {
            log.add("insert:" + command.status());
            if (rows.putIfAbsent(command.commandId(), command) != null) {
                throw new IllegalStateException("主键冲突：" + command.commandId());
            }
        }

        @Override
        public synchronized boolean confirmPreview(String commandId, String previewDigest, long nowMs) {
            GmItemCommand command = rows.get(commandId);
            if (command == null || command.status() != GmItemCommandStatus.PREVIEW) {
                return false;
            }
            if (command.previewDigest() == null || !command.previewDigest().equals(previewDigest)) {
                return false;
            }
            if (command.previewExpiresAtMs() == null || nowMs > command.previewExpiresAtMs()) {
                return false;
            }
            log.add("confirm");
            rows.put(commandId, withState(command, GmItemCommandStatus.ACCEPTED, command.resultCode(),
                    command.resultDetail(), command.attemptCount(), nowMs, nowMs));
            return true;
        }

        @Override
        public synchronized boolean expirePreview(String commandId, long nowMs) {
            GmItemCommand command = rows.get(commandId);
            if (command == null || command.status() != GmItemCommandStatus.PREVIEW
                    || command.previewExpiresAtMs() == null || nowMs <= command.previewExpiresAtMs()) {
                return false;
            }
            log.add("expire");
            rows.put(commandId, withState(command, GmItemCommandStatus.EXPIRED, "PREVIEW_EXPIRED",
                    "预览已过期，未确认执行", command.attemptCount(), nowMs, command.confirmedAtMs()));
            return true;
        }

        @Override
        public synchronized boolean claimForDispatch(String commandId, long nowMs, long leaseMs) {
            GmItemCommand command = rows.get(commandId);
            if (command == null) {
                return false;
            }
            boolean claimable = command.status() == GmItemCommandStatus.ACCEPTED
                    || command.status() == GmItemCommandStatus.UNKNOWN
                    || (command.status() == GmItemCommandStatus.PROCESSING
                    && dispatchedAt.getOrDefault(commandId, Long.MAX_VALUE) < nowMs - leaseMs);
            if (!claimable) {
                return false;
            }
            log.add("claim");
            dispatchedAt.put(commandId, nowMs);
            rows.put(commandId, withState(command, GmItemCommandStatus.PROCESSING, command.resultCode(),
                    command.resultDetail(), command.attemptCount() + 1, nowMs, command.confirmedAtMs()));
            return true;
        }

        @Override
        public synchronized void finish(String commandId, GmItemCommandStatus status, String resultCode,
                           String resultDetail, long nowMs) {
            finish(commandId, status, resultCode, resultDetail, null, null, nowMs);
        }

        @Override
        public synchronized void finish(String commandId, GmItemCommandStatus status, String resultCode,
                           String resultDetail, Long revisionBefore, Long revisionAfter, long nowMs) {
            log.add("finish:" + status);
            GmItemCommand command = rows.get(commandId);
            rows.put(commandId, new GmItemCommand(command.commandId(), command.operator(), command.userId(),
                    command.reason(), command.items(), command.payloadDigest(), status, resultCode,
                    resultDetail, command.attemptCount(), command.createdAtMs(), nowMs,
                    command.deliveryPath(), command.previewDigest(), command.previewResult(),
                    command.previewContext(), command.previewExpiresAtMs(), command.confirmedAtMs(),
                    revisionBefore != null ? revisionBefore : command.revisionBefore(),
                    revisionAfter != null ? revisionAfter : command.revisionAfter()));
        }

        @Override
        public synchronized List<GmItemCommand> findUnfinished(int limit) {
            // 与 JdbcGmItemCommandStore 的 SQL 同口径：PREVIEW 不属于「未定案需重试」。
            return rows.values().stream()
                    .filter(command -> command.status() == GmItemCommandStatus.ACCEPTED
                            || command.status() == GmItemCommandStatus.PROCESSING
                            || command.status() == GmItemCommandStatus.UNKNOWN)
                    .limit(limit)
                    .toList();
        }

        private static GmItemCommand withState(GmItemCommand command, GmItemCommandStatus status,
                                               String resultCode, String resultDetail, int attemptCount,
                                               long updatedAtMs, Long confirmedAtMs) {
            return new GmItemCommand(command.commandId(), command.operator(), command.userId(),
                    command.reason(), command.items(), command.payloadDigest(), status, resultCode,
                    resultDetail, attemptCount, command.createdAtMs(), updatedAtMs,
                    command.deliveryPath(), command.previewDigest(), command.previewResult(),
                    command.previewContext(), command.previewExpiresAtMs(), confirmedAtMs,
                    command.revisionBefore(), command.revisionAfter());
        }
    }

    /** 记录调用的对端；下一次的结论由用例摆好。 */
    static final class FakeClient implements UserItemGrantClient {

        final List<String> calls = new ArrayList<>();

        final List<Long> users = new ArrayList<>();

        final List<com.zyd.game.rpc.useritem.ItemGrantConfirmation> confirmations = new ArrayList<>();

        GmItemGrantView next = new GmItemGrantView("cmd-1", GmItemGrantView.OUTCOME_COMMITTED,
                "SUCCESS", "", 0L);

        RuntimeException nextError;

        @Override
        public GmItemGrantView grant(String commandId, long userId, String reason, String operator,
                                     List<GmItemCommand.Row> items) {
            return grant(commandId, userId, reason, operator, items, null);
        }

        @Override
        public GmItemGrantView grant(String commandId, long userId, String reason, String operator,
                                     List<GmItemCommand.Row> items,
                                     com.zyd.game.rpc.useritem.ItemGrantConfirmation confirmation) {
            calls.add(commandId);
            users.add(userId);
            confirmations.add(confirmation);
            if (nextError != null) {
                RuntimeException error = nextError;
                nextError = null;
                throw error;
            }
            return next;
        }
    }

    /** 预览替身：记调用次数；结论/异常由用例摆好。 */
    static final class FakePreviewClient implements UserItemPreviewClient {

        int calls;

        UserItemPreviewView next = new UserItemPreviewView(UserItemPreviewView.OUTCOME_OK, "SUCCESS", "",
                true, "INVENTORY", "inst-1", 42L, "def-digest");

        RuntimeException nextError;

        @Override
        public UserItemPreviewView preview(long userId, String reason, List<GmItemCommand.Row> items) {
            calls++;
            if (nextError != null) {
                RuntimeException error = nextError;
                nextError = null;
                throw error;
            }
            return next;
        }
    }

    /** 内存审批证据存储：语义对齐 {@code Uk_FinalCommand}（一条命令最多一个最终决定）。 */
    static final class FakeApprovalStore implements GmItemApprovalStore {

        final Map<String, List<GmItemApproval>> rows = new LinkedHashMap<>();

        @Override
        public GmItemApproval insertPending(GmItemApproval approval) {
            if (approval.decision() != GmItemApproval.Decision.PENDING) {
                throw new IllegalArgumentException("insertPending 只接受 PENDING 行");
            }
            rows.computeIfAbsent(approval.commandId(), key -> new ArrayList<>()).add(approval);
            return approval;
        }

        @Override
        public void insertFinal(GmItemApproval approval) {
            if (!approval.decision().isFinal()) {
                throw new IllegalArgumentException("insertFinal 只接受最终决定行");
            }
            List<GmItemApproval> history = rows.computeIfAbsent(approval.commandId(), key -> new ArrayList<>());
            boolean decided = history.stream().anyMatch(existing -> existing.decision().isFinal());
            if (decided) {
                throw new IllegalStateException("命令 " + approval.commandId() + " 已有最终审批决定");
            }
            history.add(approval);
        }

        @Override
        public Optional<GmItemApproval> findLatest(String commandId) {
            List<GmItemApproval> history = rows.get(commandId);
            return history == null || history.isEmpty()
                    ? Optional.empty()
                    : Optional.of(history.get(history.size() - 1));
        }

        @Override
        public List<GmItemApproval> findPending(int limit) {
            return rows.values().stream()
                    .filter(history -> !history.isEmpty()
                            && history.get(history.size() - 1).decision() == GmItemApproval.Decision.PENDING
                            && history.stream().noneMatch(row -> row.decision().isFinal()))
                    .map(history -> history.get(history.size() - 1))
                    .limit(limit)
                    .toList();
        }

        @Override
        public void insertFinalAll(List<GmItemApproval> approvals) {
            // 语义对齐事务：先全部检查，再一次性写入（任何一条冲突都不写）。
            for (GmItemApproval approval : approvals) {
                List<GmItemApproval> history = rows.getOrDefault(approval.commandId(), List.of());
                if (history.stream().anyMatch(existing -> existing.decision().isFinal())) {
                    throw new IllegalStateException("命令 " + approval.commandId() + " 已有最终审批决定");
                }
            }
            for (GmItemApproval approval : approvals) {
                rows.computeIfAbsent(approval.commandId(), key -> new ArrayList<>()).add(approval);
            }
        }
    }

    /** 内存规则表：默认空（于是走 defaultRequire）。 */
    static final class FakeRuleStore implements GmApprovalRuleStore {

        List<GmApprovalRule> rules = new ArrayList<>();

        @Override
        public List<GmApprovalRule> findAll() {
            return rules;
        }

        @Override
        public List<GmApprovalRule> replaceAll(List<GmApprovalRule.Draft> drafts, String updatedBy,
                                               long nowMs) {
            List<GmApprovalRule> written = new ArrayList<>(drafts.size());
            long id = 1;
            for (GmApprovalRule.Draft draft : drafts) {
                written.add(new GmApprovalRule(id++, draft.itemType(), draft.defineId(),
                        draft.amountAtLeast(), draft.alwaysApprove(), draft.enabled()));
            }
            rules = written;
            return rules;
        }
    }
}
