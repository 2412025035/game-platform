package com.zyd.game.gameserver.db.runtime;

import javax.sql.DataSource;

/**
 * <b>一个已建好的物理连接池</b>：数据源 + 关闭动作。
 *
 * <p><b>为什么把关闭动作单独拿一个字段</b>：{@link DbManager} 的建池接缝（{@link PoolFactory}）
 * 在用例里要能注入假池 —— 假池只需要「能数被关了几次」，不需要真的是 Hikari。
 * 若接缝直接返回 {@code HikariDataSource}，用例就只能造一个没有真实配置的 Hikari 对象，
 * 关闭行为对不对反而测不到。
 *
 * <p><b>关闭失败不吞</b>：{@link #close()} 把受检异常包成 {@link IllegalStateException}，
 * 由 {@link DbManager#destroy()} 逐池捕获并记 WARN —— 一个池关不掉不能挡住其它池，
 * 但必须留下线索。
 *
 * <p><b>并发</b>：不可变（两个字段都是构造期确定）；{@link #close()} 由 {@link DbManager}
 * 在生命周期锁内调用，本类不做重复关闭的防护（Hikari 的 {@code close()} 本身幂等）。
 */
final class PoolEntry {

    private final DataSource dataSource;

    private final AutoCloseable closeAction;

    PoolEntry(DataSource dataSource, AutoCloseable closeAction) {
        this.dataSource = dataSource;
        this.closeAction = closeAction;
    }

    DataSource dataSource() {
        return dataSource;
    }

    void close() {
        if (closeAction == null) {
            return;
        }
        try {
            closeAction.close();
        } catch (Exception e) {
            throw new IllegalStateException("<PoolEntry> 关闭连接池失败", e);
        }
    }
}
