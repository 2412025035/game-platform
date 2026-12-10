package com.zyd.game.gameserver.user.item;

import com.zyd.game.gameserver.db.shard.SingleUserShardRouter;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.item.ItemCatalog;
import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.append.AppendOnlyJournal;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;

/**
 * <b>物品写路径的测试夹具</b>：按生产方式把「快照 + 两个追加日志 + 三个仓储口」装起来，
 * 给真库用例直接用。
 *
 * <p><b>为什么要有它</b>：迁移后一次发放要碰三张表与两个日志队列，每个用例各装一遍
 * 必然漂移（尤其「刷库顺序」）。这里只装一次，顺序与生产一致：
 * 余额快照 → 命令记录 → 流水。
 *
 * <p><b>不带 outbox</b>：用例不需要磁盘溢出缓冲；队列满会直接抛，正好暴露「刷库没跟上」。
 */
public final class ItemWriteTestFixture {

    public final SnapshotStore<Long, ItemSnapshot> snapshots;

    public final SnapshotItemStore itemStore;

    public final AppendOnlyJournal<CommandRow> commandJournal;

    public final AppendOnlyJournal<LedgerRow> ledgerJournal;

    public final JournalItemCommandRecordStore commandStore;

    public final JournalItemAuditStore auditStore;

    public final UserItemService service;

    private ItemWriteTestFixture(Jdbc jdbc, ItemCatalog catalog) {
        PlatformWriteModes.ensureRegistered();
        snapshots = new SnapshotStore<>("user_item",
                new ItemSnapshotSource(new SingleUserShardRouter(jdbc, "item.user_item")));
        itemStore = new SnapshotItemStore(snapshots);
        commandJournal = new AppendOnlyJournal<>("user_item_command",
                new CommandJournalSink(new SingleUserShardRouter(jdbc, "item.user_item_command")),
                CommandRow.CODEC, 1_000, 100, null);
        ledgerJournal = new AppendOnlyJournal<>("user_item_ledger",
                new LedgerJournalSink(new SingleUserShardRouter(jdbc, "item.user_item_ledger")),
                LedgerRow.CODEC, 1_000, 100, null);
        commandStore = new JournalItemCommandRecordStore(commandJournal,
                new JdbcItemCommandRecordStore(new SingleUserShardRouter(jdbc, "item.user_item_command")));
        auditStore = new JournalItemAuditStore(ledgerJournal);
        service = new UserItemService(catalog, itemStore, auditStore, commandStore);
    }

    /** 装一套（同一个 {@link Jdbc} 上可以装多套，用来模拟「进程重启」）。 */
    public static ItemWriteTestFixture create(Jdbc jdbc, ItemCatalog catalog) {
        return new ItemWriteTestFixture(jdbc, catalog);
    }

    /** 按生产顺序刷完：余额快照 → 命令记录 → 流水。 */
    public void flushAll() {
        snapshots.flush();
        commandJournal.flush();
        ledgerJournal.flush();
    }
}
