package com.zyd.game.gameserver.user.mail;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.function.Supplier;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.gameserver.config.RuntimeSettings;
import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.gameserver.db.shard.ZoneUserShardRouter;
import com.zyd.game.gameserver.zone.config.UserDbRouteTable;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.pool.HikariPools;
import com.zyd.game.misc.mail.JdbcMailboxStore;
import com.zyd.game.misc.mail.MailboxStore;

/**
 * <b>邮箱库的连接与路由配置</b>（玩家分片 {@code user_z<originZoneId>.user_mail}，
 * 见 {@code db/schema/20-user_z.schema.sql}）。
 *
 * <h2>路由由组合根决定，不再是一个配置项</h2>
 * <ul>
 *   <li><b>生产（组合根传了 {@code UserDbRouteTable} 来源）</b>：邮件按收件人落
 *       {@code user_z<originZoneId>}（{@link ZoneUserShardRouter}），{@code url} <b>可以不配</b>
 *       —— 本进程不为单库开池；</li>
 *   <li><b>测试 / 工具（无参 {@link #loadConfigured()}）</b>：单库单表，{@code url} 必填。</li>
 * </ul>
 *
 * <p><b>{@code routingMode} 已退出（2026-12-12）</b>：与物品库同一处置 —— 它描述部署形态，
 * 两个模块各写一次只会漂移。配了在启动期失败并说明生产固定 {@code zone-prefix}。</p>
 *
 * <h2>为什么不复用物品库那个池</h2>
 * 邮件与物品是两套生命周期（过期邮件要按时间清，物品永远不能按时间清），
 * 混用会让「玩家点领取」这条链路同时压物品表的写与邮件的读。代价是多一个池，
 * 换来的是故障不互相传染。
 *
 * <h2>默认不配 = 不提供邮箱</h2>
 * 不设 {@link #CONFIG_PATH_PROPERTY} 时 {@link #loadConfigured()} 返回空：
 * 单服开发环境不一定有 {@code user_mail}。此时邮件命令明确回 {@code status=mailDisabled}
 * （见 {@link MailListeners}）—— 「这个部署没有邮箱」是一个可解释的状态。
 *
 * <p><b>配了就必须有效</b>：文件不存在、缺 {@code url}（非 zone-prefix 模式）、
 * {@code routingMode} 写错，一律在启动期抛，并列出已知键。
 *
 * <p><b>生命周期</b>：实例持有连接池，用完必须 {@link #close()}。
 */
public final class MailStoreConfig implements AutoCloseable {

    /**
     * 配置文件路径的系统属性名。
     *
     * <p><b>为什么公开</b>：部署方按它设 {@code -D}、使用手册按它写。写成包内可见会逼出
     * 第二份字符串字面量，而漂移的表现是「设了没生效」。
     */
    public static final String CONFIG_PATH_PROPERTY = "com.zyd.game.mailStoreConfigPath";

    /** 业务 XML 里的路径键（{@code msConfig.xml}）；只在 {@code -D} 未设时生效。 */
    static final String XML_KEY_CONFIG_PATH = "MailStoreConfigPath";

    static final String KEY_URL = "url";

    static final String KEY_USER = "user";

    static final String KEY_PASSWORD = "password";

    static final String KEY_DRIVER = "driver";

    /** 已不支持的键名（{@code routingMode}）：保留常量只为「配了就响亮失败」。 */
    static final String KEY_ROUTING_MODE = "routingMode";

    /** 邮件表名（目标标识的一部分，也是建表脚本里的真名）。 */
    static final String MAIL_TABLE = "user_mail";

    static final Set<String> KNOWN_KEYS =
            new LinkedHashSet<>(java.util.List.of(KEY_URL, KEY_USER, KEY_PASSWORD, KEY_DRIVER, KEY_ROUTING_MODE));

    /** {@code null} 表示本进程没有单库池（zone-prefix 且未配 url）。 */
    private final HikariDataSource dataSource;

    private final MailboxStore store;

    private MailStoreConfig(HikariDataSource dataSource, MailboxStore store) {
        this.dataSource = dataSource;
        this.store = store;
    }

    /** 不带区服拓扑的版本（{@code zone-prefix} 模式会在启动期抛，见类注释）。 */
    public static Optional<MailStoreConfig> loadConfigured() {
        return loadConfigured(null);
    }

    /**
     * 按系统属性读取配置。
     *
     * @param zoneRouteTableSupplier 组合根传入时固定走 {@code zone-prefix}（生产）；
     *                               为 {@code null} 时是单库模式（测试 / 工具）
     * @return 已装配的配置；未设 {@link #CONFIG_PATH_PROPERTY} 时为空
     * @throws IllegalStateException 路径已设但文件不存在、缺 {@code url}（单库模式）、
     *                               或写了已退出的 {@code routingMode}
     */
    public static Optional<MailStoreConfig> loadConfigured(Supplier<UserDbRouteTable> zoneRouteTableSupplier) {
        String path = System.getProperty(CONFIG_PATH_PROPERTY);
        if (path == null || path.isBlank()) {
            // 业务 XML 的运行时开关（IDE 零 -D）：-D 永远优先。
            path = RuntimeSettings.xmlValue(XML_KEY_CONFIG_PATH).orElse(null);
        }
        Properties properties = new Properties();
        boolean explicit = path != null && !path.isBlank();
        if (!explicit) {
            // 没配就走默认：生产（有路由表来源）只需要知道表在哪，凭证来自资源库；
            // 单库（测试 / 工具）才需要 url，那种场景仍由调用方显式给配置。
            if (zoneRouteTableSupplier == null) {
                return Optional.empty();
            }
            properties.setProperty(KEY_USER, RuntimeSettings.xmlValue("Resource_User").orElse(""));
            properties.setProperty(KEY_PASSWORD, RuntimeSettings.xmlValue("Resource_Password").orElse(""));
        } else {
            Path file = Path.of(path.trim());
            if (!Files.isRegularFile(file)) {
                throw new IllegalStateException("邮箱库配置 " + CONFIG_PATH_PROPERTY + "=" + path
                        + " 指向的文件不存在；改对路径，或删掉这一项（生产按资源库自动连）");
            }
            try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                properties.load(reader);
            } catch (java.io.IOException e) {
                throw new UncheckedIOException("读不了邮箱库配置：" + file, e);
            }
        }
        String retiredRoutingMode = properties.getProperty(KEY_ROUTING_MODE);
        if (retiredRoutingMode != null && !retiredRoutingMode.isBlank()) {
            throw new IllegalStateException("邮箱库配置里不支持 " + KEY_ROUTING_MODE + "="
                    + retiredRoutingMode.trim() + "：邮件按收件人的区号前缀落 user_z<originZoneId>"
                    + "（由组合根固定），单库只用于测试。删掉这一行即可；已知键 " + KNOWN_KEYS);
        }
        boolean zonePrefix = zoneRouteTableSupplier != null;
        String url = properties.getProperty(KEY_URL);
        if ((url == null || url.isBlank()) && !zonePrefix) {
            throw new IllegalStateException("邮箱库配置缺 " + KEY_URL + "（已知键 " + KNOWN_KEYS
                    + "）；单库模式没有 url 就不知道该连哪个库，不能猜一个默认值");
        }
        HikariDataSource dataSource = null;
        MailboxStore store;
        if (zonePrefix) {
            store = new ShardedMailboxStore(new ZoneUserShardRouter(zoneRouteTableSupplier,
                    DbManager.getInstance()::asSqlExecutor, MAIL_TABLE));
        } else {
            dataSource = HikariPools.create(url,
                    properties.getProperty(KEY_USER),
                    properties.getProperty(KEY_PASSWORD),
                    properties.getProperty(KEY_DRIVER),
                    null,
                    "user-mail");
            store = new JdbcMailboxStore(new Jdbc(dataSource));
        }
        return Optional.of(new MailStoreConfig(dataSource, store));
    }

    /** @return 邮件仓储（只暴露仓储接口，调用方拿不到连接池） */
    public MailboxStore store() {
        return store;
    }

    @Override
    public void close() {
        if (dataSource != null) {
            dataSource.close();
        }
    }
}
