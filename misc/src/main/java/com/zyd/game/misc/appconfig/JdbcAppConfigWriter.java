package com.zyd.game.misc.appconfig;

import java.util.ArrayList;
import java.util.List;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@link AppConfigWriter} 的 JDBC 实现：写 {@code app_config}、{@code app_config_version}
 * 与 {@code app_config_publish}（结构见 {@code db/schema/11-platform_config.schema.sql}）。
 *
 * <h2>为什么三张表必须在同一个事务里</h2>
 * 写值、bump 版本、写记录 —— 缺任何一件事都会留下自相矛盾的现场：
 * <ul>
 * <li>值换了、版本没变 → 所有按版本轮询的进程<b>永远</b>看不到这次改动，而库里看着是对的；</li>
 * <li>值换了、记录没写 → 事后查不到是谁改的（行上的 {@code UpdatedBy} 只留最后一次）；</li>
 * <li>版本变了、值没写 → 进程白拉一次全量，发现没变化（无害但会误导排障）。</li>
 * </ul>
 * 这三件在一个事务里，只可能是「全生效」或「全没生效」。GM 不是游戏服，
 * {@code inTransaction} 正是给这类角色用的（游戏服里一条显式事务都不开）。
 *
 * <h2>版本号怎么分配</h2>
 * 取 {@code max(现在时刻, 旧版本 + 1)}：
 * <ul>
 * <li>用毫秒量级而不是小整数自增 —— 与旧 {@code config_param} 的批次号口径一致，
 *     将来若要从历史记录里对账，两边的号段不会撞；</li>
 * <li>仍然保证<b>单调递增</b>，所以「版本变了才拉全量」这个判据不会漏。</li>
 * </ul>
 *
 * <h2>为什么 upsert 而不是「先删再插」</h2>
 * 主键 {@code (Env, Scope, GroupName, AppKey)} 已能唯一定位一行，upsert 不会留下历史行；
 * 而「先删再插」在两步之间有一瞬间「键不存在」，读侧正好在这一刻刷新就会拿到默认值。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态，本类只持有不可变字段，可共享。所有写都在版本行上串行化。
 */
public final class JdbcAppConfigWriter implements AppConfigWriter {

    private static final String UPSERT =
            "INSERT INTO app_config (Env, Scope, GroupName, AppKey, AppValue, ValueType,"
                    + " RestartRequired, UpdatedBy, Reason, UpdatedAtMs, Version)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                    + " ON DUPLICATE KEY UPDATE AppValue = VALUES(AppValue),"
                    + " ValueType = VALUES(ValueType),"
                    + " RestartRequired = VALUES(RestartRequired),"
                    + " UpdatedBy = VALUES(UpdatedBy),"
                    + " Reason = VALUES(Reason),"
                    + " UpdatedAtMs = VALUES(UpdatedAtMs),"
                    + " Version = VALUES(Version)";

    private static final String DELETE_ONE =
            "DELETE FROM app_config WHERE Env = ? AND Scope = ? AND GroupName = ? AND AppKey = ?";

    private static final String SELECT_VERSION =
            "SELECT Version FROM app_config_version WHERE Env = ? FOR UPDATE";

    private static final String BUMP_VERSION =
            "INSERT INTO app_config_version (Env, Version, UpdatedAtMs) VALUES (?, ?, ?)"
                    + " ON DUPLICATE KEY UPDATE Version = VALUES(Version), UpdatedAtMs = VALUES(UpdatedAtMs)";

    private static final String INSERT_RECORD =
            "INSERT INTO app_config_publish"
                    + " (Env, BatchVersion, Source, Digest, RowsParsed, RowsWritten, RowsDeleted,"
                    + " Operator, Reason, CreatedAtMs)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    /** {@code UpdatedBy} 列宽。 */
    private static final int MAX_OPERATOR = 64;

    /** {@code Reason} 列宽。 */
    private static final int MAX_REASON = 255;

    /** {@code Source} 列宽。 */
    private static final int MAX_SOURCE = 255;

    /** 单键改在变更记录里的 {@code Source}（一眼能看出不是整批发布）。 */
    public static final String SOURCE_SINGLE = "gm:single";

    private final Jdbc jdbc;

    public JdbcAppConfigWriter(Jdbc jdbc) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能是 null");
        }
        this.jdbc = jdbc;
    }

    @Override
    public AppConfigEntry put(String env, AppConfigEntry.Scope scope, String group, String key,
                              String value, AppConfigEntry.ValueType type, boolean restartRequired,
                              String operator, String reason) {
        requireText(env, "环境名");
        requireText(key, "键");
        requireText(operator, "操作员");
        if (scope == null) {
            throw new IllegalArgumentException("Scope 不能为 null（ENV 或 BIZ）");
        }
        AppConfigEntry.ValueType actualType = type == null ? AppConfigEntry.ValueType.STRING : type;
        String normalized = actualType.normalize(value);
        String actualGroup = group == null ? "" : group;
        String actualReason = checkLength(reason == null ? "" : reason, MAX_REASON, "原因");
        String actualOperator = checkLength(operator, MAX_OPERATOR, "操作员");

        long nowMs = System.currentTimeMillis();
        long version = jdbc.inTransaction(tx -> {
            long next = nextVersion(tx, env, nowMs);
            tx.update(UPSERT, env, scope.name(), actualGroup, key, normalized, actualType.name(),
                    restartRequired ? 1 : 0, actualOperator, actualReason, nowMs, next);
            tx.update(INSERT_RECORD, env, next, SOURCE_SINGLE, digestOf(normalized),
                    1, 1, 0, actualOperator, actualReason, nowMs);
            return next;
        });
        return new AppConfigEntry(env, scope, actualGroup, key, normalized, actualType,
                restartRequired, actualOperator, actualReason, nowMs, version);
    }

    @Override
    public boolean delete(String env, AppConfigEntry.Scope scope, String group, String key,
                          String operator, String reason) {
        requireText(env, "环境名");
        requireText(key, "键");
        requireText(operator, "操作员");
        if (scope == null) {
            throw new IllegalArgumentException("Scope 不能为 null（ENV 或 BIZ）");
        }
        String actualGroup = group == null ? "" : group;
        String actualReason = checkLength(reason == null ? "" : reason, MAX_REASON, "原因");
        String actualOperator = checkLength(operator, MAX_OPERATOR, "操作员");

        long nowMs = System.currentTimeMillis();
        return jdbc.inTransaction(tx -> {
            int removed = tx.update(DELETE_ONE, env, scope.name(), actualGroup, key);
            if (removed == 0) {
                // 本来就没有这个键：不 bump 版本、不记变更 —— 否则「删了一次没删到」会制造
                // 一次假的版本变化，所有进程白拉一遍全量。
                return false;
            }
            long next = nextVersion(tx, env, nowMs);
            tx.update(INSERT_RECORD, env, next, SOURCE_SINGLE, digestOf(scope + "/" + actualGroup + "." + key),
                    0, 0, 1, actualOperator, actualReason, nowMs);
            return true;
        });
    }

    @Override
    public long publish(String env, List<AppConfigEntry> rows, List<Key> deleteKeys,
                        String source, String digest, int rowsParsed, String operator, String reason,
                        long nowMs) {
        requireText(env, "环境名");
        requireText(operator, "操作员");
        requireText(source, "来源");
        requireText(digest, "摘要");
        if (rows == null || deleteKeys == null) {
            throw new IllegalArgumentException("rows / deleteKeys 不能是 null（没有就给空列表）");
        }
        if (rowsParsed < rows.size()) {
            throw new IllegalArgumentException(
                    "解析行数不能少于写入行数（parsed=" + rowsParsed + ", written=" + rows.size() + "）");
        }
        String actualSource = checkLength(source, MAX_SOURCE, "来源");
        String actualReason = checkLength(reason == null ? "" : reason, MAX_REASON, "原因");
        String actualOperator = checkLength(operator, MAX_OPERATOR, "操作员");

        List<Object[]> upserts = new ArrayList<Object[]>(rows.size());
        for (AppConfigEntry row : rows) {
            if (row == null) {
                throw new IllegalArgumentException("rows 里不能有 null");
            }
            String normalized = row.type().normalize(row.value());
            upserts.add(new Object[] {env, row.scope().name(), row.group(), row.key(), normalized,
                    row.type().name(), row.restartRequired() ? 1 : 0, actualOperator, actualReason,
                    nowMs, 0L});
        }
        List<Object[]> deletes = new ArrayList<Object[]>(deleteKeys.size());
        for (Key key : deleteKeys) {
            if (key == null) {
                throw new IllegalArgumentException("deleteKeys 里不能有 null");
            }
            deletes.add(new Object[] {env, key.scope().name(), key.group(), key.key()});
        }

        return jdbc.inTransaction(tx -> {
            long next = nextVersion(tx, env, nowMs);
            for (Object[] args : upserts) {
                // 批次号在事务里才确定，所以逐条补进去（行数是几十到几百，不是热点路径）。
                args[10] = next;
                tx.update(UPSERT, args);
            }
            for (Object[] args : deletes) {
                tx.update(DELETE_ONE, args);
            }
            tx.update(INSERT_RECORD, env, next, actualSource, digest, rowsParsed, upserts.size(),
                    deletes.size(), actualOperator, actualReason, nowMs);
            return next;
        });
    }

    /**
     * 分配并写回新版本号（必须在事务里、且在写数据之前）。
     *
     * <p>{@code SELECT ... FOR UPDATE} 把版本行锁住：两个并发发布会排队，
     * 后提交的那个拿到更大的号。没有这把锁时两次并发可能算出同一个 {@code next}，
     * 于是两次改动在历史上共用一个批次号 —— 对账时分不清。
     */
    private static long nextVersion(com.zyd.game.jdbc.Tx tx, String env, long nowMs) {
        long current = tx.queryOne(SELECT_VERSION, rs -> rs.getLong(1), env).orElse(0L);
        long next = Math.max(nowMs, current + 1);
        tx.update(BUMP_VERSION, env, next, nowMs);
        return next;
    }

    /**
     * 单键改的「内容摘要」：让变更记录里也有一个可直接比对的指纹。
     *
     * <p>不为了安全，只为了对账：两份记录摘要相同 = 写的是同一个值。
     */
    private static String digestOf(String content) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16));
                hex.append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 不提供 SHA-256", e);
        }
    }

    private static String checkLength(String value, int max, String name) {
        if (value.length() > max) {
            throw new IllegalArgumentException(name + "过长（上限 " + max + " 字符，实际 " + value.length() + "）");
        }
        return value;
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + "不能为空");
        }
    }
}
