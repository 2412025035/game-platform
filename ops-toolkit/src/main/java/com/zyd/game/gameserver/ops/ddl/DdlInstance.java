package com.zyd.game.gameserver.ops.ddl;

import java.util.Objects;

/**
 * <b>一个物理 MySQL 实例的连接参数</b>（URL + 账号 + 口令）。
 *
 * <h2>为什么单独一个类型</h2>
 * 计划（{@link DdlPlan}）按实例分组，执行器（{@link DdlExecutor}）按实例复用连接；
 * 而「口令绝不进日志」这条只能靠<b>类型自己</b>保证 —— {@link #toString()} 与
 * {@link #displayName()} 都不含口令，调用方想打错也打不出来。
 *
 * <h2>相等性为什么包含口令</h2>
 * 与 {@code ConnPoolSpec} 同一口径：口令不同就是不同的连接（不同账号可能看到不同的库）。
 * 把它从相等性里去掉会让「两个账号指向同一实例」被错误地合并成一个。
 *
 * <p><b>并发</b>：不可变 record，可安全共享。
 */
public record DdlInstance(String url, String user, String password) {

    public DdlInstance {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("<DdlInstance> url 不能为空");
        }
        if (user == null || user.isBlank()) {
            throw new IllegalArgumentException("<DdlInstance> user 不能为空：url=" + url);
        }
        password = password == null ? "" : password;
    }

    /**
     * 报告里用的短名：{@code host:port}（从 JDBC URL 里取，取不到时返回 {@code <url>} 的摘要）。
     *
     * <p><b>为什么不用整条 URL</b>：URL 可能带 {@code ?user=...&password=...}（虽然本工程不这么配），
     * 整条打进报告等于把口令写进文件。
     */
    public String displayName() {
        int schemeEnd = url.indexOf("//");
        if (schemeEnd < 0) {
            return "<url>";
        }
        int start = schemeEnd + 2;
        int end = url.length();
        int slash = url.indexOf('/', start);
        if (slash > 0) {
            end = slash;
        }
        int query = url.indexOf('?', start);
        if (query > 0 && query < end) {
            end = query;
        }
        String hostPort = url.substring(start, end);
        return hostPort.isEmpty() ? "<url>" : hostPort;
    }

    @Override
    public String toString() {
        return "DdlInstance[" + displayName() + ", user=" + user + ", ******]";
    }

    /** 便于用例构造（{@code null} 口令视为空串）。 */
    static DdlInstance of(String url, String user, String password) {
        return new DdlInstance(Objects.requireNonNull(url, "url"), Objects.requireNonNull(user, "user"), password);
    }
}
