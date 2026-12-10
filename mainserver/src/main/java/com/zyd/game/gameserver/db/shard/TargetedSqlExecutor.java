package com.zyd.game.gameserver.db.shard;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.zyd.game.jdbc.RowMapper;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>带目标标记的数据层</b>：把目标标识写进每一条 SQL 的日志，再委托给真正的执行器。
 *
 * <h2>它解决什么问题</h2>
 * 分片路由发生在仓储内部，调用方只看到「查了一下库」。SQL 成功时没有任何痕迹能说明
 * 它落到了 {@code user_z7} 还是 {@code user_z8}；失败时也只有底层异常里的库名，
 * 而 {@code Jdbc}（单库模式）连库名都不带。本类在每次执行前后各留一条带目标的记录：
 * <ul>
 *   <li>成功：DEBUG {@code <shard user_z7.user_item> query SELECT ...}；</li>
 *   <li>失败：WARN 同一条目标 + SQL + 原因，然后<b>原样抛出</b>。</li>
 * </ul>
 *
 * <h2>为什么用独立 logger（{@link #LOGGER_NAME}）</h2>
 * 目标日志要能单独开关：生产上默认只看失败（WARN），排障时把
 * {@code com.zyd.game.gameserver.db.shard.SqlRoute} 调到 DEBUG 就能按目标筛 SQL，
 * 而不用把整个 {@code com.zyd.game.gameserver} 开到 DEBUG（那会把配置加载、心跳、
 * 用户上下文的日志一起放开）。级别配置见 {@code log4j2.xml} 里的同名 logger。
 *
 * <h2>为什么不改写异常类型</h2>
 * 调用方按 {@code DataAccessException} 或 {@code IllegalStateException} 分支（例如
 * {@code JdbcItemCommandRecordStore.saveAll} 按 SQLState 23000 判重复写入）。
 * 在这里包一层新异常会改掉那些分支的语义，所以失败只记日志、不换类型。
 *
 * <h2>为什么不打印参数值</h2>
 * 参数里是玩家数据（余额、邮件正文）。日志只保留目标、操作名与 SQL 文本，
 * 需要看参数时在用例或调试器里看。
 *
 * <p><b>并发</b>：无可变状态；委托对象本身线程安全（{@link SqlExecutor} 的约定）。
 */
final class TargetedSqlExecutor implements SqlExecutor {

    /**
     * 路由日志的独立 logger 名。
     *
     * <p>部署方按这个名字调级别：{@code INFO}（默认，只看失败）或 {@code DEBUG}（逐条 SQL 带目标）。
     * 写成常量是为了让「改级别要写哪个名字」只有一处来源。
     */
    static final String LOGGER_NAME = "com.zyd.game.gameserver.db.shard.SqlRoute";

    private static final Logger log = LoggerFactory.getLogger(LOGGER_NAME);

    private final String targetId;

    private final SqlExecutor delegate;

    TargetedSqlExecutor(String targetId, SqlExecutor delegate) {
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalArgumentException("targetId 不能为空：日志里没有它就回答不了「这条 SQL 去了哪」");
        }
        if (delegate == null) {
            throw new IllegalArgumentException("delegate 不能为 null：target=" + targetId);
        }
        this.targetId = targetId;
        this.delegate = delegate;
    }

    @Override
    public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        before("query", sql);
        try {
            return delegate.query(sql, mapper, args);
        } catch (RuntimeException e) {
            throw failed("query", sql, e);
        }
    }

    @Override
    public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args) {
        before("queryOne", sql);
        try {
            return delegate.queryOne(sql, mapper, args);
        } catch (RuntimeException e) {
            throw failed("queryOne", sql, e);
        }
    }

    @Override
    public OptionalLong queryLong(String sql, Object... args) {
        before("queryLong", sql);
        try {
            return delegate.queryLong(sql, args);
        } catch (RuntimeException e) {
            throw failed("queryLong", sql, e);
        }
    }

    @Override
    public Optional<String> queryString(String sql, Object... args) {
        before("queryString", sql);
        try {
            return delegate.queryString(sql, args);
        } catch (RuntimeException e) {
            throw failed("queryString", sql, e);
        }
    }

    @Override
    public int update(String sql, Object... args) {
        before("update", sql);
        try {
            return delegate.update(sql, args);
        } catch (RuntimeException e) {
            throw failed("update", sql, e);
        }
    }

    @Override
    public int[] batch(String sql, List<Object[]> batchArgs) {
        before("batch", sql);
        try {
            return delegate.batch(sql, batchArgs);
        } catch (RuntimeException e) {
            throw failed("batch", sql, e);
        }
    }

    private void before(String operation, String sql) {
        if (log.isDebugEnabled()) {
            log.debug("<shard {}> {} {}", targetId, operation, sql);
        }
    }

    /**
     * 记下失败并返回原异常（调用方 {@code throw failed(...)}）。
     *
     * <p>返回原对象而不是新异常：保留调用方的 catch 分支与 cause 链，
     * 也保留底层已经带上的库名/SQL（{@code JdbcDb} 的消息里两者都有）。
     */
    private RuntimeException failed(String operation, String sql, RuntimeException error) {
        log.warn("<shard {}> {} 失败：sql={} 原因={}", targetId, operation, sql, error.toString());
        return error;
    }

    /** 排障用：日志或异常消息里打印执行器时能直接看到目标。 */
    @Override
    public String toString() {
        return "TargetedSqlExecutor[target=" + targetId + "]";
    }
}
