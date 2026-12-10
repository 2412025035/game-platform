package com.zyd.game.gameserver.db.config;

import java.util.Collections;
import java.util.Map;

/**
 * 一个连接池的建池参数：<b>连接池实现类 + 驱动 + URL + 账号 + 属性表</b>。
 *
 * <p><b>定位</b>：{@link ResourceDbConfigLoader} 的产物，交给建池层（S3 / {@code data-support}）使用。
 * 不可变值对象 —— 配置树读出来之后不应该再被谁改。
 *
 * <p><b>口令</b>：{@link #password()} 是<b>已解密</b>的明文。本类的 {@code toString()} 不打印它，
 * 日志里也不要打 —— 与外部实现的 {@code ConnPoolInfo.toString()} 同一口径（那里是 {@code ******}）。
 *
 * <p><b>并发</b>：不可变；可安全共享。
 *
 * <p><b>{@link #equals} / {@link #hashCode} 是「去重键」，不是装饰</b>：多个逻辑库常常指向
 * <b>同一个物理库</b>（基线里 14 个逻辑库全部指向 {@code rds001}，账号级别与池参数也相同）。
 * 外部实现按 {@code ConnPoolInfo} 的值去重，于是 14 个逻辑库共用<b>一个</b>连接池；
 * {@code DbManager} 用本类做 Map 的键，语义必须一致 —— 否则每个逻辑库各建一个池，
 * 启动时同时拉起 14 × {@code minimumIdle} 条连接（实测 280 条，超过 MySQL 默认
 * {@code max_connections=200}，日志里 60 条 {@code Too many connections}）。
 * 口令参与比较（口令不同就是不同的池），但 {@link #toString()} 仍然不打印它。
 */
public final class ConnPoolSpec {

    private final String className;
    private final String driver;
    private final String url;
    private final String user;
    private final String password;
    private final Map<String, String> properties;

    public ConnPoolSpec(String className, String driver, String url, String user, String password,
                        Map<String, String> properties) {
        this.className = className;
        this.driver = driver;
        this.url = url;
        this.user = user;
        this.password = password;
        this.properties = properties == null ? Collections.<String, String>emptyMap()
                : Collections.unmodifiableMap(properties);
    }

    /** 连接池实现类名（资源库 {@code connPool/connPoolClassName}）。 */
    public String className() {
        return className;
    }

    /** JDBC 驱动类名；<b>空串表示交给 JDBC 4 按 URL 自动发现</b>（本机的用法）。 */
    public String driver() {
        return driver;
    }

    /** 已把 {@code ${IP}} / {@code ${Port}} 替换掉的完整 URL。 */
    public String url() {
        return url;
    }

    public String user() {
        return user;
    }

    /** <b>已解密</b>的口令明文；不要打印、不要写日志。 */
    public String password() {
        return password;
    }

    /** 连接池属性（{@code resourceconf} 里该作用域下的其余键值）。 */
    public Map<String, String> properties() {
        return properties;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ConnPoolSpec)) {
            return false;
        }
        ConnPoolSpec that = (ConnPoolSpec) other;
        return eq(className, that.className)
                && eq(driver, that.driver)
                && eq(url, that.url)
                && eq(user, that.user)
                && eq(password, that.password)
                && properties.equals(that.properties);
    }

    @Override
    public int hashCode() {
        int result = className == null ? 0 : className.hashCode();
        result = 31 * result + (driver == null ? 0 : driver.hashCode());
        result = 31 * result + (url == null ? 0 : url.hashCode());
        result = 31 * result + (user == null ? 0 : user.hashCode());
        result = 31 * result + (password == null ? 0 : password.hashCode());
        result = 31 * result + properties.hashCode();
        return result;
    }

    private static boolean eq(String left, String right) {
        return left == null ? right == null : left.equals(right);
    }

    @Override
    public String toString() {
        return "ConnPoolSpec[className=" + className + ", driver=" + driver + ", url=" + url
                + ", user=" + user + ", ******, properties=" + properties + ']';
    }
}
