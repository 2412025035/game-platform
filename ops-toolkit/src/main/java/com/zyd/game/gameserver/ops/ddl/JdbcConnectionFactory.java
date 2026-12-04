package com.zyd.game.gameserver.ops.ddl;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;

/**
 * <b>按实例开一个 JDBC 连接</b>：把「怎么连」与「连上之后做什么」分开。
 *
 * <p><b>为什么要一个接口</b>：用例不能连真实 MySQL（驱动不在依赖里，见包注释），
 * 而「扫描实例上有哪些库」「逐库执行语句」这两条逻辑必须能测。把「开连接」抽成接口，
 * 用例可以给一个假的实现（甚至不需要 JDBC）。
 *
 * <p><b>并发</b>：实现必须线程安全（本工具目前单线程，但接口不假定这一点）。
 */
@FunctionalInterface
public interface JdbcConnectionFactory {

    /**
     * 打开到该实例的连接（<b>不指定库</b>；要切库请用 {@link Connection#setCatalog(String)}）。
     *
     * @throws SQLException 连不上 / 认证失败
     */
    Connection open(DdlInstance instance) throws SQLException;

    /**
     * 生产实现：{@link DriverManager} + 可选的显式驱动类名。
     *
     * <p><b>驱动为什么可能为空</b>：本模块<b>不声明</b> JDBC 驱动依赖（MySQL Connector/J 是
     * GPL-2.0，与 AGPL 不兼容），由部署方把驱动放进 classpath。为空时交给 JDBC 4 的
     * {@code ServiceLoader} 按 URL 自动发现；非空时先 {@code Class.forName}，
     * 加载不到就<b>直接失败</b>并指名类名（否则报错会变成「No suitable driver」，
     * 看不出是驱动没放进来还是 URL 写错）。
     */
    static JdbcConnectionFactory driverManager(String driverClassName) {
        if (driverClassName != null && !driverClassName.isBlank()) {
            try {
                Class.forName(driverClassName.trim());
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("<JdbcConnectionFactory> 驱动类不在 classpath："
                        + driverClassName + "（驱动不进本模块依赖，由部署方提供）", e);
            }
        }
        return instance -> DriverManager.getConnection(instance.url(), instance.user(), instance.password());
    }
}
