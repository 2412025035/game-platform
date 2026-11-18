package com.zyd.game.misc.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 假的 {@link ConfigRowSource}：喂固定行、可注入失败、记录调用顺序。
 *
 * <p><b>为什么需要它</b>：本包的核心判据（缺失键取默认值、{@code "#"} 分隔、只收 {@code IsUsing=1} 的行、
 * 刷新失败保留旧快照）与"连不连库"无关。有了这个假来源，这些判据可以在<b>没有数据库</b>的机器上被测到，
 * 而真正碰 JDBC 的只有 {@link JdbcConfigRowSource} 一个类。
 *
 * <p><b>并发</b>：不是线程安全的，只给单线程用例用。
 */
final class FakeConfigRowSource implements ConfigRowSource {

    private final List<String> events;

    private List<List<String>> rows = Collections.emptyList();

    private RuntimeException failure;

    private int queryCount;

    /**
     * @param events 与 {@link RecordingReloadScheduler} 共用的顺序日志；{@code null} 表示不记录
     */
    FakeConfigRowSource(List<String> events) {
        this.events = events;
    }

    /** 设定下一次（以及之后每次）查询返回的行。 */
    void setRows(List<List<String>> rows) {
        this.rows = rows == null ? Collections.<List<String>>emptyList() : rows;
    }

    /** 让之后的查询抛出这个异常；传 {@code null} 恢复正常。 */
    void failWith(RuntimeException failure) {
        this.failure = failure;
    }

    int queryCount() {
        return queryCount;
    }

    @Override
    public List<List<String>> query(String sql) {
        queryCount++;
        if (events != null) {
            events.add("query");
        }
        RuntimeException currentFailure = failure;
        if (currentFailure != null) {
            throw currentFailure;
        }
        return new ArrayList<List<String>>(rows);
    }
}
