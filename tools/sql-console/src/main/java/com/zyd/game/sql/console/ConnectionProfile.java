package com.zyd.game.sql.console;

/**
 * <b>一条连接配置</b>：连哪个库、用谁的身份、可选指定驱动类名。
 *
 * <h2>口令的两种存法</h2>
 * {@code rememberPassword=true}（默认）时口令随配置明文写进 {@code profiles.json}；
 * {@code false} 时只留在进程内存里，重启后需要重新输入。页面上的口令输入框<b>不回显</b>
 * 已存的口令：留空表示「保持原口令不变」，这样编辑其它字段时不会把口令冲掉。
 *
 * <h2>为什么是可变 POJO 而不是 record</h2>
 * gson 2.8.9 反序列化 record 不可靠（final 字段靠反射写入），而配置文件需要读回来。
 * 可变性在这里没有代价：配置只在保存路径上被整体替换，读出去的都是 {@link #copy()} 副本。
 *
 * <h2>并发</h2>
 * 本类型不是线程安全的，但它的所有读写都发生在 {@link ProfileStore} 的锁内，
 * 离开 {@code ProfileStore} 的一律是副本。
 */
public final class ConnectionProfile {

    private String id = "";
    private String name = "";
    private String url = "";
    private String user = "";
    private String password = "";
    private String driverClass = "";
    private boolean rememberPassword = true;

    /** gson 反序列化需要无参构造。 */
    public ConnectionProfile() {
    }

    /** 深拷贝（含口令）。HTTP 层与业务层之间只传副本，避免外部改到存储里的对象。 */
    public ConnectionProfile copy() {
        ConnectionProfile copy = new ConnectionProfile();
        copy.id = id;
        copy.name = name;
        copy.url = url;
        copy.user = user;
        copy.password = password;
        copy.driverClass = driverClass;
        copy.rememberPassword = rememberPassword;
        return copy;
    }

    /** 落盘用：口令置空。 */
    public ConnectionProfile copyWithoutPassword() {
        ConnectionProfile copy = copy();
        copy.password = "";
        return copy;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getUser() {
        return user;
    }

    public void setUser(String user) {
        this.user = user;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public String getDriverClass() {
        return driverClass;
    }

    public void setDriverClass(String driverClass) {
        this.driverClass = driverClass;
    }

    public boolean isRememberPassword() {
        return rememberPassword;
    }

    public void setRememberPassword(boolean rememberPassword) {
        this.rememberPassword = rememberPassword;
    }
}
