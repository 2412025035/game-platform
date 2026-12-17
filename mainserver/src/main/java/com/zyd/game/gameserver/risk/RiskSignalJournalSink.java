package com.zyd.game.gameserver.risk;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.gameserver.db.shard.ShardedStore;
import com.zyd.game.gameserver.db.shard.UserShardRouter;
import com.zyd.game.jdbc.ShardedBatchWriter;
import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.misc.storage.append.JournalSink;
import com.zyd.game.risk.CommandType;

/**
 * <b>行为信号的批量写入口</b>：按玩家分片聚合成一条多行 INSERT，主键幂等。
 *
 * <h2>为什么主键里带时刻与序号</h2>
 * 信号没有业务幂等键（它记录的是「发生了一次」）。{@code (UserId, ServerTsMs, Seq, Cmd)}
 * 由采集点自然给出、且同一毫秒内不会撞，所以重试与 outbox 回放都安全；
 * 反过来，如果改用自增主键，回放就会把同一次操作记成两次，间隔分布被污染。
 *
 * <h2>为什么按目标聚合</h2>
 * 与物品流水同一条理由：同一分片的多行合成一条语句，跨分片的行绝不能合进去
 * （那会让另一分片永久缺一段数据，而两边都不报错）。
 *
 * <p><b>并发</b>：只被刷库线程按批调用，无状态。
 */
public final class RiskSignalJournalSink implements JournalSink<RiskSignal> {

    /** 表名（也用于日志与错误消息）。 */
    public static final String TABLE = "risk_signal_log";

    private static final String SQL_HEAD =
            "INSERT INTO risk_signal_log(UserId, ServerTsMs, Seq, Cmd, AccountId, CommandType,"
                    + " IntervalMs, ResultCode) VALUES ";

    private static final String SQL_ROW = "(?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String SQL_TAIL = " ON DUPLICATE KEY UPDATE ServerTsMs = ServerTsMs";

    private final ShardedStore<SqlExecutor> shards;

    public RiskSignalJournalSink(UserShardRouter router) {
        if (router == null) {
            throw new IllegalArgumentException("router 不能为 null（连接由组合根给，本模块不建池）");
        }
        this.shards = new ShardedStore<SqlExecutor>(router, (targetId, executor) -> executor);
    }

    @Override
    public void write(List<RiskSignal> batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        Map<String, List<Object[]>> rowsByTarget = new LinkedHashMap<>();
        for (RiskSignal row : batch) {
            rowsByTarget.computeIfAbsent(shards.targetOf(row.userId()), ignored -> new ArrayList<>())
                    .add(new Object[] {row.userId(), row.serverTsMs(), row.seq(), row.cmd(),
                            row.accountId(), row.commandTypeName(), row.intervalMs(),
                            row.result().name()});
        }
        // 失败抛 ShardedBatchException；日志层会把整批留在重试队列，下一轮再写（幂等）。
        ShardedBatchWriter.write(id -> shards.forTarget(id)::update, SQL_HEAD, SQL_ROW, SQL_TAIL,
                rowsByTarget);
    }
}
