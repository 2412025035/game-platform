package com.zyd.game.gameserver.zone.storage;

import java.util.Objects;
import java.util.function.Function;
import java.util.function.Supplier;

import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;
import com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>合服单元 → 库执行器</b>：{@code unitId} 解析到 {@code zone_u<unitId>} 库的 {@link SqlExecutor}。
 *
 * <h2>为什么「找不到就抛」而不是回落默认库</h2>
 * 回落会让「查错服」变成静默的错数据：库存在、表存在、SQL 成功，只是那些行属于另一个单元。
 * 这类错误在测试环境里完全看不出来（只有一个单元时永远命中），上线后表现为
 * 「A 服的活动配置出现在 B 服」。所以三种情况一律抛，且消息里带 {@code unitId}：
 * <ul>
 *   <li>本机拓扑快照里没有这个单元（{@code unitId} 不属于本进程承载的单元）；</li>
 *   <li>单元配置里的 {@code zoneDbName} 为空；</li>
 *   <li>该库别名没在 {@link DbManager} 登记（取执行器时抛，或被包装后抛）。</li>
 * </ul>
 *
 * <h2>为什么每次都重新读快照</h2>
 * 热更会整份替换 {@link ZoneTopologySnapshot}（新增/合掉单元、改库名）。
 * 把快照缓存成字段就等于「热更后仍然路由到旧库」，而旧库在合服后会被删掉 ——
 * 表现为运行期突然报「表不存在」。所以这里只持有 {@link Supplier}，每次调用都取一次。
 *
 * <h2>用法</h2>
 * <pre>{@code
 * ZoneDbRouter router = ZoneDbRouter.of(zoneService::getTopologySnapshot);
 * SqlExecutor db = router.executorOf(unitId);
 * }</pre>
 *
 * <p><b>并发</b>：无状态，线程安全。快照替换与读取之间由 {@link ZoneTopologySnapshot} 的不可变性保证。
 */
public final class ZoneDbRouter {

    private final Supplier<ZoneTopologySnapshot> snapshots;

    private final Function<String, SqlExecutor> executorLookup;

    /**
     * @param snapshots      当前拓扑快照的提供者（不能返回 {@code null}；热更后要能看到新快照）
     * @param executorLookup 库别名 → 执行器（生产用 {@link DbManager#asSqlExecutor(String)}；
     *                       单测注入假实现，避免拉起连接池）
     */
    public ZoneDbRouter(Supplier<ZoneTopologySnapshot> snapshots, Function<String, SqlExecutor> executorLookup) {
        this.snapshots = Objects.requireNonNull(snapshots, "snapshots 不能为 null");
        this.executorLookup = Objects.requireNonNull(executorLookup, "executorLookup 不能为 null");
    }

    /** 生产装配：快照由调用方给，执行器走 {@link DbManager}（懒建池、与库共享同一连接池）。 */
    public static ZoneDbRouter of(Supplier<ZoneTopologySnapshot> snapshots) {
        return new ZoneDbRouter(snapshots, DbManager.getInstance()::asSqlExecutor);
    }

    /**
     * 该单元的库别名（{@code ZoneResource.ZoneDbName}）。
     *
     * @throws IllegalArgumentException {@code unitId <= 0}
     * @throws IllegalStateException    快照里没有该单元，或该单元的库别名未配置
     */
    public String zoneDbNameOf(int unitId) {
        return zoneDbNameOf(snapshots.get(), unitId);
    }

    /**
     * 在<b>调用方已经读到的那个快照</b>里解析库名。
     *
     * <p><b>为什么需要它</b>：{@code ZoneShardRouter} 先要从快照里拿到 {@code unitId}，
     * 再解析库名。若两步各读一次 {@link #snapshots}，中间发生热更就可能出现
     * 「unitId 来自旧快照、库名来自新快照」—— 目标拼出来是另一个单元的库，而且不会报错。
     * 传入同一个快照实例即可消除这个跨版本窗口。
     */
    String zoneDbNameOf(ZoneTopologySnapshot snapshot, int unitId) {
        if (unitId <= 0) {
            throw new IllegalArgumentException("<ZoneDbRouter> unitId 必须为正：unitId=" + unitId);
        }
        if (snapshot == null) {
            throw new IllegalStateException("<ZoneDbRouter> 拓扑快照为 null：unitId=" + unitId
                    + "（加载器还没成功过？绝不回落到默认库）");
        }
        ZoneResourceConfig unit = snapshot.unitById(unitId);
        if (unit == null) {
            throw new IllegalStateException("<ZoneDbRouter> 本机拓扑里没有这个合服单元：unitId=" + unitId
                    + " 已加载单元=" + snapshot.unitsById().keySet()
                    + "。别的进程承载的单元不归本机管；绝不回落到默认库");
        }
        String zoneDbName = unit.getZoneDbName();
        if (zoneDbName == null || zoneDbName.isBlank()) {
            throw new IllegalStateException("<ZoneDbRouter> 单元的库别名未配置：unitId=" + unitId
                    + "（ZoneResource.ZoneDbName 为空；不猜库名，绝不回落到默认库）");
        }
        return zoneDbName;
    }

    /**
     * 该单元的库执行器。
     *
     * @throws IllegalArgumentException {@code unitId <= 0}
     * @throws IllegalStateException    单元不存在、库别名未配置、库别名未在 {@link DbManager} 登记，
     *                                  或查找返回了 {@code null}
     */
    public SqlExecutor executorOf(int unitId) {
        String zoneDbName = zoneDbNameOf(unitId);
        SqlExecutor executor;
        try {
            executor = executorLookup.apply(zoneDbName);
        } catch (RuntimeException cause) {
            // 包装而不是吞掉：DbManager 的消息里有「已登记哪些库」，但不知道是哪个 unitId 在问。
            throw new IllegalStateException("<ZoneDbRouter> 取合服单元库失败：unitId=" + unitId
                    + " zoneDbName=" + zoneDbName
                    + "（该库别名必须在 DbManager 登记过；绝不回落到默认库）", cause);
        }
        if (executor == null) {
            throw new IllegalStateException("<ZoneDbRouter> 库别名的执行器为 null：unitId=" + unitId
                    + " zoneDbName=" + zoneDbName + "（绝不回落到默认库）");
        }
        return executor;
    }

    @Override
    public String toString() {
        return "ZoneDbRouter[]";
    }
}
