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
 * <h2>为什么错误不在这里抛</h2>
 * 本方法在组合根构造期被调用；在那里抛会让 {@code ConfigInitialManager} 的类初始化失败，
 * 报错变成一个 {@code ExceptionInInitializerError}，看不出缺哪个键。所以「缺 url / 缺 env /
 * 不认识的 source」都推迟到第一次 {@link ConfigSnapshotSource#materialize()}，
 * 由启动链按普通启动失败处理并指名具体属性。
 *
 * <p><b>并发</b>：无状态；返回的对象只在启动链与热更入口使用。
 */
public final class ConfigSnapshotSources {

    private ConfigSnapshotSources() {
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
            String url = trim(System.getProperty("com.zyd.game.configSnapshotJdbcUrl"));
            if (url == null) {
                throw new IllegalStateException("默认从库读内容表，但没有配置数据库：请设 -D"
                        + "com.zyd.game.configSnapshotJdbcUrl（+ User / Password），"
                        + "或显式改用 -D" + ConfigTablesInitial.CONFIG_SOURCE_PROPERTY + "=file");
            }
            String env = trim(System.getProperty(ConfigTablesInitial.CONFIG_ENV_PROPERTY));
            if (env == null) {
                throw new IllegalStateException("从库读内容表需要指定环境：-D"
                        + ConfigTablesInitial.CONFIG_ENV_PROPERTY + "=dev|test|prod");
            }
            String user = trim(System.getProperty("com.zyd.game.configSnapshotJdbcUser"));
            String password = System.getProperty("com.zyd.game.configSnapshotJdbcPassword", "");
            String cache = trim(System.getProperty("com.zyd.game.configSnapshotCacheDir"));
            Path cacheRoot = Path.of(cache == null ? "config-cache" : cache);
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

    /** 空串与空白视为「没配」。 */
    private static String trim(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
