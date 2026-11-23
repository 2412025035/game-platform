package com.zyd.game.jdbc.pool;

/**
 * 一条「驱动 + 它要用在哪里」的记录，只给 {@link DriverPreflight} 用。
 *
 * <p><b>为什么是这样一个哑类型</b>：体检要做的事只有两件 —— 判断驱动类名能不能加载、
 * 把受影响的连接地址列出来。如果让它直接吃外部的连接池配置类型（例如某个构件的
 * {@code ConnPoolInfo}），这个公共模块就得依赖那个构件，而它恰恰是「待退出、且没有许可证声明」
 * 的那一类。用一个只含两个字段的记录，装配层负责把外部配置翻译过来。
 *
 * @param driver   驱动类名；可为 null / 空白（含义见 {@link DriverPreflight}）
 * @param location 受影响的连接地址（JDBC URL 或库别名），仅用于日志
 */
public record DriverRef(String driver, String location) {
}
