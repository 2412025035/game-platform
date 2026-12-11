package com.zyd.game.gameserver.user.item;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.gameserver.db.shard.ShardedStore;
import com.zyd.game.jdbc.ShardedBatchWriter;
import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.misc.storage.append.JournalSink;

/**
 * <b>审计流水的批量写入口</b>：一条多行 INSERT，幂等。
 *
 * <h2>为什么是 {@code ON DUPLICATE KEY UPDATE Seq = Seq}</h2>
 * 唯一键 {@code (CommandId, ItemType, DefineId)} 让「同一事实只存在一条」。
 * 写入用空更新而不是 {@code INSERT IGNORE}：前者在重复时仍返回受影响行数语义清晰，
 * 后者会静默吞掉其它错误（例如列太长）—— 那些错误必须暴露。
 *
 * <h2>为什么不需要「已写目标」报告</h2>
 * 旧的分片批量写失败时报告「已写完的目标」，调用方据此精确回并增量。
 * 追加日志没有「回并」：整批重试一次，已经写进去的行因为幂等而变成空操作。
 * 这是幂等带来的最大简化。
 *
 * <h2>为什么一行里同时写「增量」与「溢出三数」（2026-12-11 裁决 4）</h2>
 * 唯一键 {@code (CommandId, ItemType, DefineId)} 只允许「一条命令对一项一行」，溢出行不能另开一行；
 * 所以把「应发 / 实发 / 溢出 / 策略 / 折算余数」并进同一行。补列之前写下的老行这三个数是 0、
 * 策略是空串，语义就是「这一行没有溢出可解释」，查询与回放都不受影响。
 *
 * <p><b>并发</b>：只被日志的刷库线程按批调用，无状态。
 */
public final class LedgerJournalSink implements JournalSink<LedgerRow> {

    private static final String SQL_HEAD =
            "INSERT INTO user_item_ledger(CommandId, UserId, ItemType, DefineId, Delta, PayloadDigest, Reason,"
                    + " OccurredAtMs, Requested, Granted, Overflow, Policy, Remainder) VALUES ";

    private static final String SQL_ROW = "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String SQL_TAIL = " ON DUPLICATE KEY UPDATE Seq = Seq";

    /**
     * 目标 → 数据层。批量写按目标聚合后经它执行，所以每条语句的 DEBUG/WARN 日志里
     * 都带目标（形如 {@code <shard user_z7.user_item_ledger> update INSERT ...}）。
     */
    private final ShardedStore<SqlExecutor> shards;

    public LedgerJournalSink(ShardRouter router) {
        if (router == null) {
            throw new IllegalArgumentException("router 不能为 null（连接由组合根给，本模块不建池）");
        }
        this.shards = new ShardedStore<SqlExecutor>(router, (targetId, executor) -> executor);
    }

    @Override
    public void write(List<LedgerRow> batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        Map<String, List<Object[]>> rowsByTarget = new LinkedHashMap<>();
        for (LedgerRow row : batch) {
            rowsByTarget.computeIfAbsent(shards.targetOf(row.userId()), ignored -> new ArrayList<>())
                    .add(new Object[] {row.commandId(), row.userId(), row.type().storageName(),
                            row.defineId(), row.delta(), row.payloadDigest(), row.reason(),
                            row.occurredAtMs(), row.requested(), row.granted(), row.overflow(),
                            row.policy(), row.remainder()});
        }
        // 失败抛 ShardedBatchException；日志层会把整批留在重试队列，下一轮再写（幂等）。
        ShardedBatchWriter.write(id -> shards.forTarget(id)::update, SQL_HEAD, SQL_ROW, SQL_TAIL,
                rowsByTarget);
    }
}
