package com.zyd.game.gameserver.zone.placement;

import com.zyd.game.gameserver.zone.ZoneUnit;

/**
 * 业务持有合服单元的句柄。<b>{@code closeScope} 之后所有访问抛 {@link IllegalStateException}</b>。
 * <p>
 * 托管的是 {@link ZoneUnit}（合服单元），不是 {@code Zone}（单个区服视图）：
 * 业务真正长期引用的是单元（它持有连接与在线表），{@code Zone} 只是按 {@code zoneId} 过滤的视图。
 *
 * <h2>为什么要有这层</h2>
 * 切主（归属切换）后，旧进程必须<b>立刻</b>拒绝继续读写旧单元 —— 否则新旧两个持有者会双写同一份
 * 在线表/库。{@link ZoneUnit#isClosed()} 是 CAS 置位的"本进程不再持有该单元"标记，
 * 本类把它变成"每次取用都检查"的入口。
 *
 * <h2>两个 isClosed 的区别（踩过的坑）</h2>
 * <ul>
 *   <li>{@link ZoneUnit#isClosed()}：本进程已不再持有该单元 —— <b>能</b>用作失效判断；</li>
 *   <li>{@code Zone#isClosed()}：本区在线用户已清空 —— <b>不能</b>，空区服恒为 true。</li>
 * </ul>
 *
 * <h2>并发约定</h2>
 * 不可变引用 + {@link ZoneUnit} 内部的 {@code AtomicBoolean}；{@link #close()} 幂等。
 */
public final class ZoneScopeHandle {

    private final int unitId;
    private final ZoneUnit resource;

    public ZoneScopeHandle(int unitId, ZoneUnit resource) {
        this.unitId = unitId;
        this.resource = java.util.Objects.requireNonNull(resource, "resource");
    }

    /**
     * 取用合服单元。每次取用都检查；关闭后抛，避免切主后继续读写旧单元。
     *
     * @throws IllegalStateException 该单元已交接给其它进程
     */
    public ZoneUnit resource() {
        if (resource.isClosed()) {
            throw new IllegalStateException("zone unit handed over: " + unitId);
        }
        return resource;
    }

    public int unitId() {
        return unitId;
    }

    /**
     * 由交接路径调用；幂等。
     * <p>
     * 只置"不再持有"标记，不在这里做刷库 —— 刷库必须发生在关闭之前（见排空协调器的顺序铁律）。
     */
    public void close() {
        resource.close();
    }
}
