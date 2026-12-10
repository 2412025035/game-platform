package com.zyd.game.gameserver.user.item;

import java.util.List;
import java.util.Objects;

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
        append(command);
    }

    @Override
    public void recordAll(List<ItemCommand> commands) {
        if (commands == null) {
            return;
        }
        for (ItemCommand command : commands) {
            append(command);
        }
    }

    private void append(ItemCommand command) {
        Objects.requireNonNull(command, "command 不能为 null");
        long occurredAtMs = System.currentTimeMillis();
        String digest = ItemCommandDigests.digestOf(command);
        for (ItemCommand.Delta delta : command.deltas()) {
            journal.append(new LedgerRow(command.commandId(), command.userId(), delta.type(),
                    delta.defineId(), delta.delta(), digest, command.reason(), occurredAtMs));
        }
    }
}
