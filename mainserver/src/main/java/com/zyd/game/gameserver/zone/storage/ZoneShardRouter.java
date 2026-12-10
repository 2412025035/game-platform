package com.zyd.game.gameserver.zone.storage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.function.Function;
import java.util.function.Supplier;

import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.gameserver.db.shard.ShardRouter;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;
import com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>按区服 id 的库路由</b>：{@code zoneId → unitId → zone_u<unitId>.<table>}。
 *
 * <h2>与 {@link ZoneDbRouter} 的分工</h2>
 * {@link ZoneDbRouter} 只认合服单元（{@code unitId}），它回答「这个单元的库叫什么」；
 * 本类多一步「区号 → 单元」，因为调用方手里通常是 {@code zoneId}（活动、排行榜、世界 Boss
 * 都按区服配置）。把这一步收在这里，调用点就不必各自去 {@code ZoneTopologySnapshot}
 * 查一次单元、再拼一次库名 —— 那正是「A 服的配置出现在 B 服」的来源。
 *
 * <h2>区号解析包含合服重定向</h2>
 * 活着的区查 {@code 区号 → 单元}；已被合掉的老区查 {@link ZoneTopologySnapshot#redirectIndex()}
 * 沿合服链走到最终单元。规则只在 {@link ZoneTopologySnapshot#unitIdOfZone(int)} 一处，
 * 玩家路由（{@code UserDbRouteTable}）与区服路由共用同一份重定向数据。
 *
 * <h2>失败语义</h2>
 * 未知区、单元不归本机、库别名为空、库别名没登记 —— 一律抛并带 {@code zoneId + unitId}，
 * <b>绝不回落到默认库</b>。回落会让「查错服」变成静默的错数据：库存在、表存在、SQL 成功，
 * 只是那些行属于另一个单元。
 *
 * <h2>表名为什么不强制小写下划线</h2>
 * 新模型（{@code user_item} / {@code user_mail}）是全小写下划线，但区服库里还有历史驼峰表
 * （例如 {@code C_ZoneCounter}）。本类只负责「哪个库」，表名的大小写约定由各表自己的建表脚本决定；
 * 云 RDS 大小写敏感实例上写错表名会在 SQL 阶段响亮失败，不需要在这里拦。
 *
 * <p><b>并发</b>：无状态（每次调用重新读快照），线程安全。快照替换与读取之间由
 * {@link ZoneTopologySnapshot} 的不可变性保证。
 */
public final class ZoneShardRouter implements ShardRouter {

    private final Supplier<ZoneTopologySnapshot> snapshots;

    private final Function<String, SqlExecutor> executorLookup;

    private final ZoneDbRouter unitRouter;

    private final String tableName;

    /**
     * @param snapshots      当前拓扑快照的提供者（不能返回 {@code null}；热更后要能看到新快照）
     * @param executorLookup 库别名 → 执行器（生产用 {@link DbManager#asSqlExecutor(String)}）
     * @param tableName      表名（写进目标标识，也是批量聚合的边界）
     */
    public ZoneShardRouter(Supplier<ZoneTopologySnapshot> snapshots,
                           Function<String, SqlExecutor> executorLookup,
                           String tableName) {
        this.snapshots = Objects.requireNonNull(snapshots, "snapshots 不能为 null");
        this.executorLookup = Objects.requireNonNull(executorLookup, "executorLookup 不能为 null");
        if (tableName == null || tableName.isBlank()) {
            throw new IllegalArgumentException("<ZoneShardRouter> tableName 不能为空：它是目标标识的一部分");
        }
        this.tableName = tableName.trim();
        this.unitRouter = new ZoneDbRouter(snapshots, executorLookup);
    }

    /** 生产装配：快照由调用方给，执行器走 {@link DbManager}（懒建池、与库共享同一连接池）。 */
    public static ZoneShardRouter of(Supplier<ZoneTopologySnapshot> snapshots, String tableName) {
        return new ZoneShardRouter(snapshots, DbManager.getInstance()::asSqlExecutor, tableName);
    }

    @Override
    public String targetOf(long shardKey) {
        return zoneDbNameOf(zoneIdOf(shardKey)) + "." + tableName;
    }

    /**
     * 区号对应的区服库别名（不含表名）。
     *
     * <p>给「手里只有 zoneId、但需要库名做诊断/建表」的调用方；真正读写请用
     * {@link #targetOf(long)} / {@code ShardedStore#handleOf(long)}（它们带表名与目标日志）。
     *
     * @throws IllegalArgumentException 区号非正
     * @throws IllegalStateException    区号没有单元、单元不归本机、库别名为空/没登记
     */
    public String zoneDbNameOf(int zoneId) {
        if (zoneId <= 0) {
            throw new IllegalArgumentException("<ZoneShardRouter> 区服 id 必须为正：zoneId=" + zoneId);
        }
        ZoneTopologySnapshot snapshot = snapshots.get();
        if (snapshot == null) {
            throw new IllegalStateException("<ZoneShardRouter> 拓扑快照为 null：zoneId=" + zoneId
                    + " table=" + tableName + "（加载器还没成功过？绝不回落到默认库）");
        }
        OptionalInt unitId = snapshot.unitIdOfZone(zoneId);
        if (unitId.isEmpty()) {
            throw new IllegalStateException("<ZoneShardRouter> 区号没有对应的合服单元：zoneId=" + zoneId
                    + " table=" + tableName
                    + "。先查区服配置与合服记录，不要靠重试绕过；绝不回落到默认库");
        }
        try {
            return unitRouter.zoneDbNameOf(snapshot, unitId.getAsInt());
        } catch (RuntimeException cause) {
            throw new IllegalStateException("<ZoneShardRouter> 区服库解析失败：zoneId=" + zoneId
                    + " unitId=" + unitId.getAsInt() + " table=" + tableName
                    + "（单元不在本机拓扑 / 库别名为空 / 库别名没登记；绝不回落到默认库）", cause);
        }
    }

    @Override
    public SqlExecutor databaseFor(String targetId) {
        if (targetId == null || targetId.isBlank()) {
            throw new IllegalStateException("<ZoneShardRouter> 目标标识为空：table=" + tableName);
        }
        int dot = targetId.lastIndexOf('.');
        if (dot <= 0 || dot == targetId.length() - 1) {
            throw new IllegalStateException("<ZoneShardRouter> 目标标识里没有库别名：" + targetId
                    + "（期望形如 <库别名>." + tableName + "）");
        }
        String alias = targetId.substring(0, dot);
        SqlExecutor executor;
        try {
            executor = executorLookup.apply(alias);
        } catch (RuntimeException cause) {
            throw new IllegalStateException("<ZoneShardRouter> 取区服库失败：target=" + targetId
                    + " alias=" + alias + "（该库别名必须在 DbManager 登记过）", cause);
        }
        if (executor == null) {
            throw new IllegalStateException("<ZoneShardRouter> 库别名没有对应的数据层：" + alias
                    + "（DbManager 里没登记这个库？）");
        }
        return executor;
    }

    /**
     * 默认目标：本机拓扑里第一个单元的库。
     *
     * <p>只用于建表这类「只需要一个库」的动作；真正的读写必须用
     * {@link #targetOf(long)} / {@code ShardedStore#handleOf(long)} 指定区号。
     */
    @Override
    public String defaultTargetId() {
        ZoneTopologySnapshot snapshot = snapshots.get();
        if (snapshot == null || snapshot.unitsById().isEmpty()) {
            throw new IllegalStateException("<ZoneShardRouter> 没有可用的合服单元：table=" + tableName
                    + "（拓扑还没加载？）");
        }
        String zoneDbName = snapshot.unitsById().values().iterator().next().getZoneDbName();
        if (zoneDbName == null || zoneDbName.isBlank()) {
            throw new IllegalStateException("<ZoneShardRouter> 第一个单元的库别名为空：table=" + tableName);
        }
        return zoneDbName + "." + tableName;
    }

    /**
     * 本机全部合服单元的库（建表用：每个单元的库都要有一份表）。
     *
     * <p>不含「已合掉的老区」的库 —— 老区数据已经并进目标单元，它们的表就在目标单元里。
     *
     * @throws IllegalStateException 某个单元的库别名为空（不跳过：跳过会让那个单元缺表）
     */
    @Override
    public List<String> allTargetIds() {
        ZoneTopologySnapshot snapshot = snapshots.get();
        if (snapshot == null) {
            throw new IllegalStateException("<ZoneShardRouter> 拓扑快照为 null：table=" + tableName);
        }
        List<String> targets = new ArrayList<String>(snapshot.unitsById().size());
        for (ZoneResourceConfig unit : snapshot.unitsById().values()) {
            String zoneDbName = unit.getZoneDbName();
            if (zoneDbName == null || zoneDbName.isBlank()) {
                throw new IllegalStateException("<ZoneShardRouter> 单元的库别名为空：unitId="
                        + unit.getZoneResourceId() + " table=" + tableName
                        + "（跳过它会让这个单元缺表，运行期报「表不存在」）");
            }
            targets.add(zoneDbName + "." + tableName);
        }
        return Collections.unmodifiableList(targets);
    }

    private static int zoneIdOf(long shardKey) {
        if (shardKey <= 0 || shardKey > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("<ZoneShardRouter> 区服 id 必须是正的 int：zoneId=" + shardKey);
        }
        return (int) shardKey;
    }

    @Override
    public String toString() {
        return "ZoneShardRouter[" + tableName + "]";
    }
}
