package com.zyd.game.misc.config;

import java.util.ArrayList;
import java.util.List;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@link ConfigRowSource} 的 JDBC 实现：用自有数据层（{@code data-support}，包 {@code com.zyd.game.jdbc}）
 * 执行 SQL，逐列按字符串取。
 *
 * <p><b>为什么所有列都取字符串</b>：配置表里的类型五花八门（{@code int} / {@code varchar} / {@code tinyint}），
 * 而缓存最终都存成"键 → 字符串"。统一按字符串取，可以让"库里是 {@code 1} 还是 {@code true}"这件事
 * 由<b>业务侧</b>决定（{@code getValueAsBoolean} 用 {@code Boolean.parseBoolean}，非 {@code "true"} 一律 false），
 * 而不是在这里按列类型猜 —— 猜错的表现是"配了没生效"。
 *
 * <p><b>本类只负责搬数据</b>：不解析、不校验、不给默认值。那些在 {@link CommonConfigCache} /
 * {@link PackageStateConfig} 里，且有用例覆盖（不需要库）。
 *
 * <p><b>并发</b>：{@link Jdbc} 无可变状态，本类也无可变状态，可安全共享。
 *
 * <p><b>边界</b>：只读；不做事务（配置读取天然是单条 SELECT）；不做重试 —— 刷新失败由调用方决定
 * 是"保留旧快照继续服务"还是"标记未就绪"（这两种判据不同，不该藏在这一层）。
 */
public final class JdbcConfigRowSource implements ConfigRowSource {

    private final Jdbc jdbc;

    public JdbcConfigRowSource(Jdbc jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public List<List<String>> query(String sql) {
        // 列数以结果集元数据为准：调用方只写 SQL，不需要额外报列数（少一处能写错的地方）。
        return jdbc.query(sql, resultSet -> {
            int columnCount = resultSet.getMetaData().getColumnCount();
            List<String> row = new ArrayList<String>(columnCount);
            for (int column = 1; column <= columnCount; column++) {
                row.add(resultSet.getString(column));
            }
            return row;
        });
    }
}
