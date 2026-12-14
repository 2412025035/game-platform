package com.zyd.game.gameserver.config.tables;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.configsnapshot.JdbcConfigSnapshotStore;

import java.nio.file.Path;

/**
 * <b>按系统属性决定「配置从哪来」</b>，并给出对应的来源实现。
 *
 * <h2>优先级（这是本类唯一的规则）</h2>
 * <ol>
 *   <li>显式 {@code -Dcom.zyd.game.configSource=db|file} —— 以它为准；</li>
 *   <li>没写 source，但写了 {@code -Dcom.zyd.game.configDir}（或旧名）—— 视为 <b>file</b>
 *       （部署方已经明确指向了一个目录）；</li>
 *   <li>两者都没写 —— <b>默认 db</b>（2026-12-08 用户定：内容表默认从库读，GM 切生效版本）。</li>
 * </ol>
 *
 * <h2>默认 db 时连哪个库（零参数启动）</h2>
 * 没写 {@code -Dcom.zyd.game.configSnapshotJdbcUrl} 时，{@code ServerLauncher} 在启动前用
 * {@code msWorkspaceConfig.xml} 的 {@code Resource_URL}（+ {@code Resource_User} /
 * {@code Resource_Password}）推导出 {@code platform_config} 的连接（同一个实例，只换库名，
 * 见 {@link #platformConfigUrl(String)}），环境名取 {@code msWorkspaceConfig.xml} 的
 * {@code Config_Env}。所以本地开发（内置配置指向本机库）<b>不需要任何启动参数</b>；
 * 部署方要连别的实例/环境时仍用 {@code -D} 覆盖。
 *
 * <h2>为什么错误不在这里抛</h2>
 * 本方法在组合根构造期被调用；在那里抛会让 {@code ConfigInitialManager} 的类初始化失败，
 * 报错变成一个 {@code ExceptionInInitializerError}，看不出缺哪个键。所以「缺 url / 缺 env /
 * 不认识的 source」都推迟到第一次 {@link ConfigSnapshotSource#materialize()}，
 * 由启动链按普通启动失败处理并指名具体属性。
 *
 * <p><b>并发</b>：无状态；返回的对象只在启动链与热更入口使用。
 */
public final class ConfigSnapshotSources {

    /** 快照库连接串的系统属性名（未设时由 {@code ServerLauncher} 按 {@code Resource_URL} 推导）。 */
    public static final String SNAPSHOT_JDBC_URL_PROPERTY = "com.zyd.game.configSnapshotJdbcUrl";

    /** 快照库账号的系统属性名（未设时沿用 {@code Resource_User}）。 */
    public static final String SNAPSHOT_JDBC_USER_PROPERTY = "com.zyd.game.configSnapshotJdbcUser";

    /** 快照库口令的系统属性名（未设时沿用 {@code Resource_Password}，密文由 {@code PwdCrypt} 解）。 */
    public static final String SNAPSHOT_JDBC_PASSWORD_PROPERTY = "com.zyd.game.configSnapshotJdbcPassword";

    /** 解包缓存目录的系统属性名（默认 {@code %USERPROFILE%\.game-platform\config-cache}）。 */
    public static final String SNAPSHOT_CACHE_DIR_PROPERTY = "com.zyd.game.configSnapshotCacheDir";

    /**
     * 快照所在的库名：{@code platform_config}（game-platform 自己的库，
     * 表见 {@code db/schema/11-platform_config.schema.sql}）。
     */
    public static final String SNAPSHOT_DATABASE_NAME = "platform_config";

    private ConfigSnapshotSources() {
    }

    /**
     * 从资源库连接串推导快照库连接串：<b>同一个实例，只换库名</b>。
     *
     * <p><b>为什么可以这样推</b>：{@code scripts/init-local-db.ps1} 把 {@code resource} 与
     * {@code platform_config} 建在同一个 MySQL 实例上；部署方若把两者放在不同实例，
     * 用 {@code -D}{@value #SNAPSHOT_JDBC_URL_PROPERTY} 显式覆盖即可（显式值优先）。
     *
     * <p>只认 {@code jdbc:...://host[:port]/db[?params]} 这一种形态（与
     * {@code JdbcUrlCatalog} 同一口径）；URL 没有 {@code //} 段时返回 {@code null}（不做猜测）。
     *
     * @param resourceUrl 资源库连接串；{@code null} / 空白返回 {@code null}
     * @return 快照库连接串；形态不认识时返回 {@code null}
     */
    public static String platformConfigUrl(String resourceUrl) {
        return withDatabaseName(resourceUrl, SNAPSHOT_DATABASE_NAME);
    }

    /**
     * 从资源库连接串推导扩容落库（{@code platform_gm}）连接串：同实例、只换库名。
     *
     * <p>与 {@link #platformConfigUrl(String)} 同一套推导：本地开发零参数即可落库；
     * 部署方要连别的实例时用 {@code -Dcom.zyd.game.permitExpansionLogConfigPath} 显式覆盖。
     *
     * @param resourceUrl 资源库连接串；{@code null} / 空白 / 形态不认识时返回 {@code null}
     */
    public static String platformGmUrl(String resourceUrl) {
        return withDatabaseName(resourceUrl, PLATFORM_GM_DATABASE_NAME);
    }

    /** 运营库名（GM 只读查询 + 扩容落库；表见 {@code db/schema/13-platform_gm.schema.sql}）。 */
    public static final String PLATFORM_GM_DATABASE_NAME = "platform_gm";

    /**
     * <b>同一个实例，只换库名</b>：{@code jdbc:...://host[:port]/db[?params]} → 换成 {@code databaseName}。
     *
     * <p>只认带 {@code //} 的形态（与 {@code JdbcUrlCatalog} 同一口径）；不认识的形态返回
     * {@code null}，不做猜测 —— 猜错会让查询打到别的库。
     */
    public static String withDatabaseName(String resourceUrl, String databaseName) {
        String url = trim(resourceUrl);
        if (url == null) {
            return null;
        }
        int schemeEnd = url.indexOf("://");
        if (schemeEnd < 0) {
            return null;
        }
        int authorityStart = schemeEnd + 3;
        int pathStart = url.indexOf('/', authorityStart);
        if (pathStart < 0) {
            return url + "/" + databaseName;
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
            // 只有 "/"（没带库名）：在 "/" 后面补库名，参数段原样保留。
            end = pathStart + 1;
        }
        return url.substring(0, pathStart + 1) + databaseName + url.substring(end);
    }

    /**
     * 解析本进程的配置来源。
     *
     * @return {@code file} 模式返回 {@code null}（调用方沿用 {@code configDir}）；
     *         否则返回一个<b>惰性</b>的库来源（缺配置时在 {@code materialize()} 抛）
     */
    public static ConfigSnapshotSource forProcess() {
        String explicit = trim(System.getProperty(ConfigTablesInitial.CONFIG_SOURCE_PROPERTY));
        if (explicit != null) {
            if ("file".equalsIgnoreCase(explicit)) {
                return null;
            }
            if (!"db".equalsIgnoreCase(explicit)) {
                return new Misconfigured("不认识的 -D" + ConfigTablesInitial.CONFIG_SOURCE_PROPERTY
                        + "=" + explicit + "（只支持 db / file）");
            }
            return new LazyJdbcSource();
        }
        if (trim(System.getProperty(ConfigTablesInitial.CONFIG_DIR_PROPERTY)) != null
                || trim(System.getProperty(ConfigTablesInitial.LEGACY_CONFIG_DIR_PROPERTY)) != null) {
            // 部署方已经用 configDir 指向目录：按文件模式，不动它。
            return null;
        }
        return new LazyJdbcSource();
    }

    /** 一个「第一次使用时才解析属性」的库来源。 */
    private static final class LazyJdbcSource implements ConfigSnapshotSource {

        private JdbcConfigSnapshotSource delegate;

        @Override
        public Path materialize() {
            return delegate().materialize();
        }

        @Override
        public String snapshotId() {
            return delegate().snapshotId();
        }

        private JdbcConfigSnapshotSource delegate() {
            if (delegate == null) {
                delegate = build();
            }
            return delegate;
        }

        private static JdbcConfigSnapshotSource build() {
            String url = trim(System.getProperty(SNAPSHOT_JDBC_URL_PROPERTY));
            if (url == null) {
                throw new IllegalStateException("默认从库读内容表，但没有可用的数据库连接："
                        + "-D" + SNAPSHOT_JDBC_URL_PROPERTY + " 未设，"
                        + "msWorkspaceConfig.xml 里也没有可用的 Resource_URL（它用来推导 "
                        + SNAPSHOT_DATABASE_NAME + " 连接）；"
                        + "请补其中一个，或显式改用 -D" + ConfigTablesInitial.CONFIG_SOURCE_PROPERTY + "=file");
            }
            String env = trim(System.getProperty(ConfigTablesInitial.CONFIG_ENV_PROPERTY));
            if (env == null) {
                throw new IllegalStateException("从库读内容表需要指定环境：-D"
                        + ConfigTablesInitial.CONFIG_ENV_PROPERTY + "=dev|test|prod，"
                        + "或在 msWorkspaceConfig.xml 里写 <Config_Env>");
            }
            String user = trim(System.getProperty(SNAPSHOT_JDBC_USER_PROPERTY));
            String password = System.getProperty(SNAPSHOT_JDBC_PASSWORD_PROPERTY, "");
            String cache = trim(System.getProperty(SNAPSHOT_CACHE_DIR_PROPERTY));
            Path cacheRoot = cache == null ? defaultCacheDir() : Path.of(cache);
            Jdbc jdbc = new Jdbc(new DriverManagerDataSource(url, user == null ? "" : user, password));
            return new JdbcConfigSnapshotSource(new JdbcConfigSnapshotStore(jdbc), env, cacheRoot);
        }
    }

    /** 配置写错（不认识的 source）：把错误推迟到 {@code materialize()}。 */
    private static final class Misconfigured implements ConfigSnapshotSource {

        private final String message;

        private Misconfigured(String message) {
            this.message = message;
        }

        @Override
        public Path materialize() {
            throw new IllegalStateException(message);
        }

        @Override
        public String snapshotId() {
            return "";
        }
    }

    /**
     * 默认解包缓存目录：{@code <user.home>/.game-platform/config-cache}。
     *
     * <p><b>为什么不再用相对路径</b>：相对路径按进程工作目录解析，从仓库根启动
     * 与从 {@code mainserver} 目录启动会各生成一份 {@code config-cache}，
     * 同一份快照在多处重复解包。固定到用户目录后，无论从哪里启动都只有一份
     * （与 config-studio 的 {@code ~/.config-studio} 同一思路）；仍然可以用
     * {@code -D}{@value #SNAPSHOT_CACHE_DIR_PROPERTY} 覆盖。
     */
    static Path defaultCacheDir() {
        return Path.of(System.getProperty("user.home"), ".game-platform", "config-cache");
    }

    /** 空串与空白视为「没配」。 */
    private static String trim(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}