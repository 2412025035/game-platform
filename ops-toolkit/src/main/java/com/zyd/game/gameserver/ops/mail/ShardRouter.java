package com.zyd.game.gameserver.ops.mail;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>从资源库解析「玩家 id 落在哪个分片实例」并缓存连接</b>。
 *
 * <h2>解析链（每一步都必须能指名失败原因）</h2>
 * <ol>
 *   <li>{@code userId → originZoneId}：{@link ZoneUserIdCodec}（十进制前缀，不查表）；</li>
 *   <li>{@code originZoneId → 库别名}：{@code zoneconfig.UserDbAlias}，
 *       为 NULL / 空白时按 {@code user_z<originZoneId>} 推导（与 {@code UserDbRouteTable} 同一口径）；</li>
 *   <li>{@code 别名 → 物理库名 + 实例名}：{@code logicdbsource}（{@code PhysicalDbs} 取第一个）；</li>
 *   <li>{@code 实例名 → IP / 端口 / 账号}：{@code physicaldbsource.AccountLevel1}（{@code user/password}）。</li>
 * </ol>
 *
 * <h2>为什么账号还要额外校验占位符</h2>
 * 本地建库脚本只在 {@code 92-resource.local-overlay.sql} 里写 {@code PLACEHOLDER/PLACEHOLDER}，
 * 真实账号由 {@code LocalResourceDbInitializer} 用仓库外 properties 回填。
 * 若跳过这一步就去连库，报错是驱动侧的「Access denied for user 'PLACEHOLDER'」——
 * 看起来像权限问题，实际是「本地库没初始化完」。所以这里直接点名并给出处置。
 *
 * <h2>URL 的 scheme 由驱动决定</h2>
 * MariaDB Connector/J 3.x 只在带 {@code permitMysqlScheme=true} 时接受 {@code jdbc:mysql:}，
 * 而 {@code jdbc:mariadb:} 不需要这个参数。两种写法都能连同一个 MySQL/MariaDB 实例，
 * 区别只在「哪个驱动认这个 URL」。所以由 {@code --shard-driver}（缺省取资源库配置的 driver）
 * 里是否含 {@code mariadb} 来选 scheme，避免把 {@code permitMysqlScheme} 传给真 MySQL 驱动
 * （那个参数它不认识，会被当成未知属性）。
 *
 * <h2>连接缓存为什么按物理库名</h2>
 * 一个进程一次执行只投递有限批次的邮件，但同一批次里同一个玩家的多封邮件会反复路由。
 * 按 {@code RealName} 缓存 {@link Jdbc}，避免同一分片重复建连接（每次 {@code getConnection}
 * 都是真的 TCP + 认证，见 {@link DriverManagerDataSource} 的注释）。
 * 不同 {@code RealName} 即使在同一实例上也要分开建 —— 库名不同，连接串就不同。
 *
 * <p><b>并发</b>：本类不是线程安全的（内部用普通 {@code HashMap} 做记忆化）。
 * 投递器单线程调用；若将来改成多线程，先把这些 Map 换成 {@code ConcurrentHashMap}。
 */
final class ShardRouter {

    /** 库名 / 实例名会被拼进 URL 与 {@code setCatalog}，只允许标识符字符。 */
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z0-9_]+");

    private static final String SQL_ZONE_ALIAS =
            "SELECT UserDbAlias FROM zoneconfig WHERE ZoneId = ?";

    private static final String SQL_LOGIC_DB =
            "SELECT RealName, PhysicalDbs FROM logicdbsource WHERE AliasName = ?";

    private static final String SQL_PHYSICAL_DB =
            "SELECT IP, Port, AccountLevel1 FROM physicaldbsource WHERE Name = ?";

    private final SqlExecutor resourceDb;

    private final boolean mariadbScheme;

    /** {@code originZoneId → 库别名}（含「按默认命名推导」的结果）。 */
    private final Map<Integer, String> zoneAliases = new HashMap<>();

    /** 库别名 → 物理库名 + 实例名。 */
    private final Map<String, LogicDb> logicDbs = new HashMap<>();

    /** 实例名 → IP / 端口 / 账号。 */
    private final Map<String, PhysicalDb> physicalDbs = new HashMap<>();

    /** 物理库名 → 已建好的 {@link Jdbc}。 */
    private final Map<String, Jdbc> shards = new HashMap<>();

    /**
     * @param resourceDb  资源库（{@code zoneconfig} / {@code logicdbsource} / {@code physicaldbsource}）
     * @param shardDriver 分片驱动类名；{@code null} / 空白 = 按 {@code jdbc:mysql} 处理。
     *                    只用于选 URL scheme，不做 {@code Class.forName}（那是 {@code JdbcProperties} 的职责）
     */
    ShardRouter(SqlExecutor resourceDb, String shardDriver) {
        this.resourceDb = resourceDb;
        this.mariadbScheme = shardDriver != null
                && shardDriver.toLowerCase(Locale.ROOT).contains("mariadb");
    }

    /**
     * 解析目标（只读资源库）。
     *
     * @throws UnroutableUserException {@code userId} 不是合法的十进制区号编码
     * @throws IllegalStateException   资源库缺行 / 账号是占位符 / 名字不是合法标识符
     */
    MailRoute routeOf(long userId) {
        int originZoneId;
        try {
            originZoneId = ZoneUserIdCodec.originZoneIdOf(userId);
        } catch (IllegalArgumentException e) {
            throw new UnroutableUserException(userId, e);
        }
        String alias = zoneAliases.computeIfAbsent(originZoneId, this::queryZoneAlias);
        LogicDb logicDb = logicDbs.computeIfAbsent(alias, this::queryLogicDb);
        return new MailRoute(originZoneId, alias, logicDb.realName(), logicDb.physicalName());
    }

    /** 目标分片的数据层（首次调用建连接，之后按物理库名复用）。 */
    SqlExecutor executorOf(MailRoute route) {
        return shards.computeIfAbsent(route.realName(), realName -> createShard(route, realName));
    }

    // ------------------------------------------------------------------ 解析

    private String queryZoneAlias(int originZoneId) {
        String configured = resourceDb.queryString(SQL_ZONE_ALIAS, originZoneId).orElse(null);
        if (configured == null || configured.isBlank()) {
            // 与 UserDbRouteTable#defaultAlias 同一口径：不显式配别名就按 user_z<区号> 推导。
            return "user_z" + originZoneId;
        }
        return requireIdentifier(configured.trim(),
                "zoneconfig.UserDbAlias（ZoneId=" + originZoneId + "）");
    }

    private LogicDb queryLogicDb(String alias) {
        List<LogicDb> rows = resourceDb.query(SQL_LOGIC_DB, rs -> new LogicDb(
                rs.getString("RealName"), firstPhysicalName(rs.getString("PhysicalDbs"), alias)), alias);
        if (rows.isEmpty()) {
            throw new IllegalStateException("资源库 logicdbsource 里没有别名「" + alias
                    + "」（zoneconfig.UserDbAlias 指向了一个不存在的库？）");
        }
        LogicDb row = rows.get(0);
        requireIdentifier(row.realName(), "logicdbsource(" + alias + ").RealName");
        requireIdentifier(row.physicalName(), "logicdbsource(" + alias + ").PhysicalDbs");
        return row;
    }

    private PhysicalDb queryPhysicalDb(String physicalName) {
        List<PhysicalDb> rows = resourceDb.query(SQL_PHYSICAL_DB, rs -> new PhysicalDb(
                rs.getString("IP"), rs.getInt("Port"), rs.getString("AccountLevel1")), physicalName);
        if (rows.isEmpty()) {
            throw new IllegalStateException("资源库 physicaldbsource 里没有实例「" + physicalName
                    + "」（logicdbsource.PhysicalDbs 写错了？）");
        }
        return rows.get(0);
    }

    /**
     * {@code logicdbsource.PhysicalDbs} 是逗号分隔的实例名列表；投递只认第一个。
     *
     * <p>不在这里「主从选一个」：本工具要写，写只能落主库；把从库也纳入选择会让
     * 「报告写 user_z18、实际写到从库」这种错误变成可能。多实例的部署应当让
     * {@code PhysicalDbs} 的第一个就是主库。
     */
    private static String firstPhysicalName(String physicalDbs, String alias) {
        if (physicalDbs != null) {
            for (String part : physicalDbs.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    return trimmed;
                }
            }
        }
        throw new IllegalStateException("logicdbsource(" + alias + ").PhysicalDbs 是空的"
                + "（没有实例就没法建连接）");
    }

    // ------------------------------------------------------------------ 建连接

    private Jdbc createShard(MailRoute route, String realName) {
        PhysicalDb physical = physicalDbs.computeIfAbsent(route.physicalName(), this::queryPhysicalDb);
        String[] account = parseAccount(physical.account(), route.physicalName());
        String url = buildUrl(physical.ip(), physical.port(), realName);
        return new Jdbc(new DriverManagerDataSource(url, account[0], account[1]));
    }

    private String buildUrl(String ip, int port, String realName) {
        String base = (mariadbScheme ? "jdbc:mariadb://" : "jdbc:mysql://")
                + ip + ":" + port + "/" + realName;
        return mariadbScheme
                ? base + "?useUnicode=true&characterEncoding=utf8"
                : base + "?useUnicode=true&characterEncoding=utf8&permitMysqlScheme=true";
    }

    /**
     * {@code AccountLevel1} 的格式是 {@code user/password}；口令里允许出现 {@code /}，
     * 所以只在<b>第一个</b>斜杠处切。
     */
    private static String[] parseAccount(String account, String physicalName) {
        if (account == null || account.indexOf('/') < 0) {
            throw new IllegalStateException("physicaldbsource(" + physicalName
                    + ").AccountLevel1 不是 user/password 形式：" + account);
        }
        int slash = account.indexOf('/');
        String user = account.substring(0, slash).trim();
        String password = account.substring(slash + 1);
        if (user.isEmpty() || password.isEmpty()) {
            throw new IllegalStateException("physicaldbsource(" + physicalName
                    + ").AccountLevel1 的账号或口令为空");
        }
        if (account.contains("PLACEHOLDER")) {
            throw new IllegalStateException("physicaldbsource(" + physicalName
                    + ") 的账号还是占位符 —— 本地库还没初始化完：先跑 "
                    + "OpenServerMain（或 LocalResourceDbInitializer）用仓库外 properties 回填真实账号");
        }
        return new String[] {user, password};
    }

    private static String requireIdentifier(String value, String what) {
        String trimmed = value == null ? "" : value.trim();
        if (!IDENTIFIER.matcher(trimmed).matches()) {
            throw new IllegalStateException(what + " 不是合法标识符：「" + value
                    + "」（会被拼进 JDBC URL / 库名，只允许字母数字下划线）");
        }
        return trimmed;
    }

    private record LogicDb(String realName, String physicalName) {
    }

    private record PhysicalDb(String ip, int port, String account) {
    }
}
