package com.zyd.game.gameserver.user.item;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.zyd.game.misc.item.ItemGrantPlan;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.storage.append.AppendOnlyJournal;

/**
 * <b>审计流水的日志版实现</b>：把命令展开成行、交给追加日志批量写库。
 *
 * <h2>与旧实现的差别</h2>
 * <ul>
 *   <li><b>不再同步写库</b>：{@link #record} 只入队，刷库由 {@code ItemFlushTarget} 按节奏驱动；</li>
 *   <li><b>幂等</b>：同一行写两次是空操作（唯一键 + 空更新）。旧实现把唯一键冲突当异常抛出，
 *       现在冲突可能是回放，两者在 SQL 层不可区分；正确性由「同一用户只有一个写者」保证；</li>
 *   <li><b>队列满时有 outbox</b>：审计行落本地文件，库恢复后自动回放（见 {@code Outbox}）。</li>
 * </ul>
 *
 * <h2>溢出怎么变成行（2026-12-11 裁决 4）</h2>
 * 溢出计划与命令里的增量<b>按（类型, 定义 id）合并成同一行</b>：唯一键 {@code (CommandId, ItemType,
 * DefineId)} 决定了「一条命令对一项只有一行」，所以溢出行不能另开一行，只能把「应发 / 实发 / 溢出 /
 * 去向」写进原来那一行。合并规则：
 * <ul>
 *   <li>这一项有溢出计划 → 用计划里的三个数（{@code delta} 取实发量；整件拒收时为 0，
 *       该行照样落库，它解释的就是「应发 5、实发 0、溢出 5」）；</li>
 *   <li>这一项没有溢出计划 → 照旧按增量写一行普通行；</li>
 *   <li>同一个键出现多个计划（折算目标与原物品撞在同一项上）→ 三个数求和，
 *       保证「应发 = 实发 + 溢出」仍然成立。</li>
 * </ul>
 * <b>形态 R 的物品也会出行</b>：溢出是「该发没发」的事实，与「这次变更要不要逐条审计」无关。
 *
 * <p><b>顺序</b>：本日志必须在余额快照之后落库（命令记录早于余额会让重试少发），
 * 顺序由组合根的 {@code OrderedFlushTarget} 表达，本类不参与判断。
 *
 * <p><b>并发</b>：{@link #record} 可来自任意业务线程（入队线程安全）；
 * 刷库线程是唯一消费者。
 */
public final class JournalItemAuditStore implements ItemAuditStore {

    private final AppendOnlyJournal<LedgerRow> journal;

    public JournalItemAuditStore(AppendOnlyJournal<LedgerRow> journal) {
        this.journal = Objects.requireNonNull(journal, "journal 不能为 null");
    }

    @Override
    public void record(ItemCommand command) {
        append(command, List.of());
    }

    @Override
    public void record(ItemCommand command, List<ItemGrantPlan> overflows) {
        append(command, overflows);
    }

    @Override
    public void recordOverflow(String commandId, long userId, String payloadDigest, String reason,
                               List<ItemGrantPlan> overflows) {
        appendRows(commandId, userId, payloadDigest, reason, System.currentTimeMillis(),
                List.of(), overflows);
    }

    @Override
    public void recordAll(List<ItemCommand> commands) {
        if (commands == null) {
            return;
        }
        for (ItemCommand command : commands) {
            append(command, List.of());
        }
    }

    private void append(ItemCommand command, List<ItemGrantPlan> overflows) {
        Objects.requireNonNull(command, "command 不能为 null");
        appendRows(command.commandId(), command.userId(), ItemCommandDigests.digestOf(command),
                command.reason(), System.currentTimeMillis(), command.deltas(), overflows);
    }

    /**
     * 把「实际写入的增量」与「溢出计划」合并成这一条命令的全部行，逐行入队。
     *
     * @param payloadDigest 命令载荷摘要；由调用方给，因为它代表<b>原始意图</b>而不是某一子集
     */
    private void appendRows(String commandId, long userId, String payloadDigest, String reason,
                            long occurredAtMs, List<ItemCommand.Delta> deltas,
                            List<ItemGrantPlan> overflows) {
        Map<String, ItemGrantPlan> merged = mergeOverflows(overflows);
        for (ItemCommand.Delta delta : deltas) {
            if (merged.containsKey(keyOf(delta.type(), delta.defineId()))) {
                // 这一项另有溢出计划：由下面那条计划行统一表达，避免同一唯一键出现两行。
                continue;
            }
            journal.append(LedgerRow.plain(commandId, userId, delta.type(), delta.defineId(),
                    delta.delta(), payloadDigest, reason, occurredAtMs));
        }
        for (ItemGrantPlan plan : merged.values()) {
            journal.append(new LedgerRow(commandId, userId, plan.type(), plan.defineId(),
                    plan.granted(), payloadDigest, reason, occurredAtMs, plan.requested(),
                    plan.granted(), plan.overflow(), plan.policy().configName(),
                    plan.convertedRemainder()));
        }
    }

    /**
     * 按（类型, 定义 id）合并溢出计划；没有溢出的计划直接忽略（它们与普通行等价）。
     *
     * <p>同一个键出现多个计划时三个数求和：唯一键不允许一行装两次，而分成两行会被
     * {@code ON DUPLICATE KEY} 吞掉后一行 —— 那等于丢记录。
     */
    private static Map<String, ItemGrantPlan> mergeOverflows(List<ItemGrantPlan> overflows) {
        Map<String, ItemGrantPlan> merged = new LinkedHashMap<>();
        if (overflows == null) {
            return merged;
        }
        for (ItemGrantPlan plan : overflows) {
            if (plan == null || !plan.hasOverflow()) {
                continue;
            }
            merged.merge(keyOf(plan.type(), plan.defineId()), plan, JournalItemAuditStore::sumPlans);
        }
        return merged;
    }

    private static ItemGrantPlan sumPlans(ItemGrantPlan left, ItemGrantPlan right) {
        return new ItemGrantPlan(left.type(), left.defineId(),
                left.requested() + right.requested(),
                left.granted() + right.granted(),
                left.overflow() + right.overflow(),
                left.policy(), 0L, null,
                left.convertedRemainder() + right.convertedRemainder(),
                left.rejected(), left.rejectReason());
    }

    private static String keyOf(ItemType type, int defineId) {
        return type.storageName() + "|" + defineId;
    }
}