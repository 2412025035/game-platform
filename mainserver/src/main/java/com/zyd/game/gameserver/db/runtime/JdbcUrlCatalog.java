package com.zyd.game.gameserver.db.runtime;

import java.util.Optional;

/**
 * <b>从 JDBC URL 里读「这条 URL 自己带没带库名」</b>。
 *
 * <p><b>为什么需要它</b>：{@link JdbcDb} 的库名（{@code catalog}）默认按<b>每次借连接</b>下发
 * （{@code setCatalog}），因为多个逻辑库常常共用一个物理池、而池配置里不能写库名。
 * 但云数据库代理（阿里云 RDS / 腾讯云 CynosDB / AWS Aurora Proxy）对 {@code setCatalog}
 * 有额外代价甚至限制：它可能触发一次往返、把会话钉在某个后端节点，个别代理直接拒绝跨库切换。
 *
 * <p>所以运维只要给该库写一条<b>带库名</b>的独立 URL（{@code jdbc:mysql://proxy:3306/user_z7}），
 * {@link DbManager} 就会把它识别成「URL 已经指定了库」、不再下发 {@code setCatalog}，
 * <b>零代码改动</b>绕过代理限制。本类就是那个识别的判据。
 *
 * <p><b>识别口径</b>：只认 {@code jdbc:<subprotocol>://<authority>/<database>} 这一种形态
 * （MySQL / MariaDB / PostgreSQL / SQL Server 都是）。库名取 authority 之后、第一个
 * {@code ?} 或 {@code ;} 之前的那一段；空段视为「没带库名」。
 * <ul>
 *   <li>{@code jdbc:mysql://host:3306/user_z7?a=1} → {@code user_z7}；</li>
 *   <li>{@code jdbc:mysql://host1:3306,host2:3306/user_z7} → {@code user_z7}（多 host 不影响）；</li>
 *   <li>{@code jdbc:mysql://host:3306/?useSSL=false} → 空（只有 {@code /}）；</li>
 *   <li>{@code jdbc:h2:mem:test} / {@code jdbc:oracle:thin:@host:1521:sid} → 空（没有 {@code //} 段，
 *       本类<b>不做猜测</b>：猜错会让本该下发的 {@code setCatalog} 被跳过，症状是「查询打到别的库」）。</li>
 * </ul>
 *
 * <p><b>并发</b>：纯静态、无状态。
 */
public final class JdbcUrlCatalog {

    private JdbcUrlCatalog() {
    }

    /**
     * URL 里显式写着的库名。
     *
     * @param jdbcUrl JDBC URL；{@code null} / 空白返回空
     * @return 库名；URL 没带库名、或形态不是 {@code jdbc:...://} 时返回 {@link Optional#empty()}
     */
    public static Optional<String> databaseOf(String jdbcUrl) {
        if (jdbcUrl == null) {
            return Optional.empty();
        }
        String url = jdbcUrl.trim();
        if (url.isEmpty()) {
            return Optional.empty();
        }
        int schemeEnd = url.indexOf("://");
        if (schemeEnd < 0) {
            // jdbc:h2:mem:xxx / jdbc:oracle:thin:@... —— 没有 authority 段，不猜
            return Optional.empty();
        }
        int authorityStart = schemeEnd + 3;
        int pathStart = url.indexOf('/', authorityStart);
        if (pathStart < 0) {
            return Optional.empty();
        }
        int end = url.length();
        int query = url.indexOf('?', pathStart);
        if (query >= 0) {
            end = Math.min(end, query);
        }
        int semicolon = url.indexOf(';', pathStart);
        if (semicolon >= 0) {
            end = Math.min(end, semicolon);
        }
        if (end <= pathStart + 1) {
            return Optional.empty();
        }
        String database = url.substring(pathStart + 1, end).trim();
        return database.isEmpty() ? Optional.<String>empty() : Optional.of(database);
    }

    /** URL 是否显式带了库名（{@link #databaseOf(String)} 的非空判定）。 */
    public static boolean hasExplicitDatabase(String jdbcUrl) {
        return databaseOf(jdbcUrl).isPresent();
    }
}
