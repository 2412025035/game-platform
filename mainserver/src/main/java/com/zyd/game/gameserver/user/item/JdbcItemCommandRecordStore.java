package com.zyd.game.gameserver.user.item;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.zyd.game.gameserver.db.shard.ShardHandle;
import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.gameserver.db.shard.ShardedStore;
import com.zyd.game.gameserver.db.shard.SingleUserShardRouter;
import com.zyd.game.jdbc.DataAccessException;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.ShardedBatchWriter;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>命令记录的 MySQL 实现</b>：判重（一条 SELECT）+ 记录（一条多行 INSERT）。
 *
 * <p><b>它不碰余额、也不写流水</b>：余额的权威在 {@code user_item}，流水在 {@code user_item_ledger}。
 * 本类只回答「这条命令做过没有」。
 *
 * <p><b>表结构</b>：{@code game-platform/db/schema/20-user_z.schema.sql} 的 {@code user_item_command}。
 *
 * <h2>为什么 {@code find} 必须带 {@code userId}</h2>
 * 命令记录按 {@code userId} 分片（与余额同源）。没有 {@code userId} 就只能扫全部库 ——
 * 那既是性能灾难，也会把「别人的记录」当成自己的判重依据。查询同时带
 * {@code CommandId} 与 {@code UserId} 两个条件：前者是主键，后者是分片边界的兜底。
 *
 * <p><b>并发</b>：无状态；单条语句由数据库串行化。
 */
public final class JdbcItemCommandRecordStore implements ItemCommandRecordStore {

    private static final String SQL_SELECT =
            "SELECT UserId, PayloadDigest, Result, CreatedAtMs, Operator, Reason FROM user_item_command"
                    + " WHERE CommandId = ? AND UserId = ?";

    private static final String SQL_INSERT_HEAD =
            "INSERT INTO user_item_command(CommandId, UserId, PayloadDigest, Result, CreatedAtMs,"
                    + " Operator, Reason) VALUES ";

    private static final String SQL_INSERT_ROW = "(?, ?, ?, ?, ?, ?, ?)";

    private static final String SINGLE_TARGET = "item.user_item_command";

    private final ShardRouter router;

    /**
     * 目标 → 数据层。命令记录只需要「执行一条 SQL」，所以工厂原样返回执行器；
     * 执行器已由 {@link ShardedStore} 带上目标标记（DEBUG 日志里能看出落到哪个库）。
     */
    private final ShardedStore<SqlExecutor> shards;

    /** 单库单表构造：内部包成 {@link SingleUserShardRouter}（与 {@code ItemSnapshotSource} 同一口径）。 */
    public JdbcItemCommandRecordStore(Jdbc jdbc) {
        this(new SingleUserShardRouter(jdbc, SINGLE_TARGET));
    }

    /**
     * 按路由构造（分片用）。
     *
     * @param router 分片路由，不能为 {@code null}
     */
    public JdbcItemCommandRecordStore(ShardRouter router) {
        if (router == null) {
            throw new IllegalArgumentException("router 不能为 null（连接由组合根给，本模块不建池）");
        }
        this.router = router;
        this.shards = new ShardedStore<SqlExecutor>(router, (targetId, executor) -> executor);
    }

    @Override
    public Optional<Record> find(long userId, String commandId) {
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空");
        }
        ShardHandle<SqlExecutor> shard = shards.handleOf(userId);
        return shard.store().queryOne(SQL_SELECT,
                rs -> new Record(commandId, rs.getLong("UserId"), rs.getString("PayloadDigest"),
                        rs.getString("Result"), rs.getLong("CreatedAtMs"),
                        rs.getString("Operator"), rs.getString("Reason")),
                commandId, userId);
    }

    @Override
    public void save(Record record) {
        saveAll(List.of(record));
    }

    @Override
    public void saveAll(List<Record> records) {
        if (records == null || records.isEmpty()) {
            return;
        }
        Map<String, List<Object[]>> rowsByTarget = new LinkedHashMap<String, List<Object[]>>();
        for (Record record : records) {
            if (record == null) {
                throw new IllegalArgumentException("记录列表里不能有 null");
            }
            String targetId = router.targetOf(record.userId());
            rowsByTarget.computeIfAbsent(targetId, key -> new ArrayList<Object[]>())
                    .add(new Object[] {record.commandId(), record.userId(), record.payloadDigest(),
                            record.result(), record.createdAtMs(), record.operator(), record.reason()});
        }
        try {
            ShardedBatchWriter.write(id -> shards.forTarget(id)::update,
                    SQL_INSERT_HEAD, SQL_INSERT_ROW, "", rowsByTarget);
        } catch (RuntimeException e) {
            DataAccessException dataAccess = findDataAccess(e);
            if (dataAccess == null || !"23000".equals(dataAccess.sqlState())) {
                throw e;
            }
            // 主键就是 commandId：并发下同一条命令被记了两次（余额可能已被加两次）。
            throw new IllegalStateException("命令记录被写入了两次（本批 " + records.size()
                    + " 条）：并发重复已发生，余额可能已经被加过两次，需要按流水核对 ——"
                    + " 闭合手段是串行上下文 / 判重记录", e);
        }
    }

    /** 在异常链里找底层 {@link DataAccessException}（分片批量写会包一层，见审计流水同款处理）。 */
    private static DataAccessException findDataAccess(Throwable error) {
        Throwable current = error;
        int guard = 8;
        while (current != null && guard-- > 0) {
            if (current instanceof DataAccessException) {
                return (DataAccessException) current;
            }
            current = current.getCause();
        }
        return null;
    }
}
