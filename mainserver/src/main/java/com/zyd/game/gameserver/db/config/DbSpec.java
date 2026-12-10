package com.zyd.game.gameserver.db.config;

import java.util.Collections;
import java.util.List;

/**
 * 一个逻辑库（{@code LogicDbSource} 的一行）：<b>别名 + 真实库名 + 库组 + 一组连接池</b>。
 *
 * <p><b>定位</b>：{@link DbGroupSpec} 的成员。{@code aliasName} 是代码里用的名字（如 {@code user_0_0}），
 * {@code realName} 是物理库名（如 {@code user}）—— 连接串常常不带库名，库名要从这里补
 * （见 {@code data-support} 的 {@code setCatalog} 说明）。
 *
 * <p><b>主从</b>：{@code enableMasterSlave} 是配置里的开关；本工程现有部署每个库只配一个池，
 * 所以 {@link #connPools()} 的第 0 个就是主库（与外部实现的 {@code connPoolInfos[0]} 一致）。
 *
 * <p><b>并发</b>：不可变；可安全共享。
 */
public final class DbSpec {

    private final String aliasName;
    private final String realName;
    private final String groupName;
    private final boolean enableDbMonitor;
    private final boolean enableMasterSlave;
    private final boolean enableJdbcMonitor;
    private final List<ConnPoolSpec> connPools;

    public DbSpec(String aliasName, String realName, String groupName, boolean enableDbMonitor,
                  boolean enableMasterSlave, boolean enableJdbcMonitor, List<ConnPoolSpec> connPools) {
        this.aliasName = aliasName;
        this.realName = realName;
        this.groupName = groupName;
        this.enableDbMonitor = enableDbMonitor;
        this.enableMasterSlave = enableMasterSlave;
        this.enableJdbcMonitor = enableJdbcMonitor;
        this.connPools = connPools == null ? Collections.<ConnPoolSpec>emptyList()
                : Collections.unmodifiableList(connPools);
    }

    /** 代码里用的库别名（{@code LogicDbSource.AliasName}）。 */
    public String aliasName() {
        return aliasName;
    }

    /** 物理库名（{@code LogicDbSource.RealName}）—— 建连接后要 {@code setCatalog} 的那个。 */
    public String realName() {
        return realName;
    }

    public String groupName() {
        return groupName;
    }

    /** 外部实现的 {@code enableDbMonitor}；本工程没有对应能力，读出来只为「配置可见」。 */
    public boolean enableDbMonitor() {
        return enableDbMonitor;
    }

    /** 配置里的主从开关；现有部署为 {@code false}，{@link #connPools()} 只有一个主库。 */
    public boolean enableMasterSlave() {
        return enableMasterSlave;
    }

    /** 是否要求 SQL 打印（p6spy）。<b>开发期工具</b>，见 {@code DbMonitorPreflight}。 */
    public boolean enableJdbcMonitor() {
        return enableJdbcMonitor;
    }

    /** 连接池列表；第 0 个是主库。 */
    public List<ConnPoolSpec> connPools() {
        return connPools;
    }

    @Override
    public String toString() {
        return "DbSpec[aliasName=" + aliasName + ", realName=" + realName + ", groupName=" + groupName
                + ", enableDbMonitor=" + enableDbMonitor + ", enableMasterSlave=" + enableMasterSlave
                + ", enableJdbcMonitor=" + enableJdbcMonitor + ", connPools=" + connPools + ']';
    }
}
