package com.zyd.game.gameserver.ops.ddl;

import java.sql.SQLException;
import java.util.List;

/**
 * <b>列出一个实例上实际存在的库名</b>（{@code SHOW DATABASES}）。
 *
 * <p><b>为什么按「实际存在的库」而不是配置</b>：配置会滞后（刚开的服还没写进资源库、
 * 刚合掉的单元还没删）。DDL 关心的是「这个实例上现在有哪些库」，以库名列表为准。
 * 资源库只负责提供<b>实例地址与账号</b>（见 {@link DdlTargetDiscovery}）。
 *
 * <p><b>并发</b>：实现必须线程安全。
 */
@FunctionalInterface
public interface DdlDatabaseScanner {

    /**
     * @return 该实例上的全部库名（不排序、不过滤；排序与过滤由调用方做）
     * @throws SQLException 连不上 / 没权限
     */
    List<String> listDatabases(DdlInstance instance) throws SQLException;
}
