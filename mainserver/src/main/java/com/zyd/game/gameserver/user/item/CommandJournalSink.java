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
 * <b>命令记录的批量写入口</b>：一条多行 INSERT，幂等。
 *
 * <h2>为什么是空更新而不是抛「并发重复」</h2>
 * 回放（outbox 重放、重试）与真正的并发重复在 SQL 层长得一样。
 * 把冲突一律当错误会让回放永远失败；把冲突一律吞掉则丢掉诊断。
 * 这里选择幂等（{@code ON DUPLICATE KEY UPDATE Result = Result}），
 * 因为正确性的保证是「同一用户只有一个写者」，不是这条诊断。
 * 判重读路径仍然能看出「这条命令做过没有」（见 {@link JournalItemCommandRecordStore}）。
 *
 * <p><b>并发</b>：只被日志的刷库线程按批调用，无状态。
 */
public final class CommandJournalSink implements JournalSink<CommandRow> {

    private static final String SQL_HEAD =
            "INSERT INTO user_item_command(CommandId, UserId, PayloadDigest, Result, CreatedAtMs,"
                    + " Operator, Reason) VALUES ";

    private static final String SQL_ROW = "(?, ?, ?, ?, ?, ?, ?)";

    private static final String SQL_TAIL = " ON DUPLICATE KEY UPDATE Result = Result";

    /**
     * 目标 → 数据层。批量写按目标聚合后经它执行，所以每条语句的 DEBUG/WARN 日志里
     * 都带目标（形如 {@code <shard user_z7.user_item_command> update INSERT ...}）。
     */
    private final ShardedStore<SqlExecutor> shards;

    public CommandJournalSink(ShardRouter router) {
        if (router == null) {
            throw new IllegalArgumentException("router 不能为 null（连接由组合根给，本模块不建池）");
        }
        this.shards = new ShardedStore<SqlExecutor>(router, (targetId, executor) -> executor);
    }

    @Override
    public void write(List<CommandRow> batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        Map<String, List<Object[]>> rowsByTarget = new LinkedHashMap<>();
        for (CommandRow row : batch) {
            rowsByTarget.computeIfAbsent(shards.targetOf(row.userId()), ignored -> new ArrayList<>())
                    .add(new Object[] {row.commandId(), row.userId(), row.payloadDigest(),
                            row.result(), row.createdAtMs(), row.operator(), row.reason()});
        }
        ShardedBatchWriter.write(id -> shards.forTarget(id)::update, SQL_HEAD, SQL_ROW, SQL_TAIL,
                rowsByTarget);
    }
}
