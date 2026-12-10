package com.zyd.game.gameserver.user.playstate;

import com.zyd.game.gameserver.db.shard.ShardHandle;
import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.gameserver.db.shard.ShardRouters;
import com.zyd.game.gameserver.db.shard.ShardedStore;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.jdbc.SqlExecutor;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

/**
 * {@link PlayStateRowSource} 的 JDBC 实现：按 {@code userId} 分库查 {@code UserPlayState}。
 *
 * <p><b>为什么按 userId 分库</b>：用户库按玩家原始区号分片（{@code user_z<originZoneId>}，
 * 见 {@code UserDbRouteTable}），同一个玩家的状态一定在他所属的那个分片上。
 * 所以先用 {@link ShardRouter} 把 id 映射到具体目标，再查 —— 不这么做就得扫全部分片。
 * 这里与物品/邮件共用 {@code RouteTableUserShardCatalog}，不另写一套选库规则。
 *
 * <p><b>{@code NOW()} 是刻意带的</b>：判定"封禁是否还有效"用的是库时间，避免多机时钟不一致。
 * 去掉它会退化成"用本机时钟判"，而那种偏差在小机器数下看不出来。
 *
 * <p><b>并发</b>：无可变状态，可共享。
 */
public final class JdbcPlayStateRowSource implements PlayStateRowSource {

    /** 表名与列名与外部实现一致（{@code PlayStateDAO} 的 {@code SELECT_PLAY_STATE}）。 */
    static final String SELECT_SQL = "SELECT *,NOW() `NowTime` FROM `UserPlayState` WHERE `UserId`=?";

    private static final String ID_COLUMN = "UserId";

    private final ShardedStore<SqlExecutor> shards;

    /** 生产装配：表名 {@code UserPlayState}（历史驼峰），路由与单用户读写同源。 */
    public JdbcPlayStateRowSource() {
        this(ShardRouters.userCatalog(ZoneService.instance::getUserDbRouteTable, "UserPlayState"));
    }

    /** 用例注入路由（避免拉起 {@code ZoneService} / {@code DbManager} 的全局状态）。 */
    JdbcPlayStateRowSource(ShardRouter router) {
        this.shards = new ShardedStore<SqlExecutor>(router, (targetId, executor) -> executor);
    }

    @Override
    public List<OwnerPlayState> select(long ownerId) {
        ShardHandle<SqlExecutor> shard = shards.handleOf(ownerId);
        List<OwnerPlayState> rows = shard.store().query(SELECT_SQL,
                JdbcPlayStateRowSource::toOwnerPlayState, ownerId);
        return List.copyOf(rows);
    }

    /**
     * 一行 → {@link OwnerPlayState}。
     *
     * <p>{@code IsForever} 用 {@code getInt(...) != 0}（不是 {@code Boolean.parseBoolean}）——
     * 后者会把 {@code "1"} 读成 {@code false}，于是"永久封禁"变成"已过期"。
     * 未知的 {@code PlayState} 数字返回 {@code null}，由 {@link OwnerPlayStates} 跳过（不炸整次查询）。
     */
    static OwnerPlayState toOwnerPlayState(ResultSet resultSet) throws SQLException {
        long id = resultSet.getLong(ID_COLUMN);
        PlayState playState = PlayState.getPlayerState(resultSet.getInt("PlayState"));
        boolean forever = resultSet.getInt("IsForever") != 0;
        return new OwnerPlayState(id, playState, forever,
                resultSet.getTimestamp("StartTime"),
                resultSet.getTimestamp("EndTime"),
                resultSet.getTimestamp("NowTime"));
    }
}