package com.zyd.game.gameserver.user.item;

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
import com.zyd.game.gameserver.db.shard.SingleUserShardRouter;
import com.zyd.game.gameserver.db.shard.UserShardRouter;
import com.zyd.game.gameserver.db.shard.ZoneUserShardRouter;
import com.zyd.game.gameserver.zone.config.UserDbRouteTable;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.pool.HikariPools;

/**
 * <b>物品库的连接与路由配置</b>：把「哪个库存玩家物品、按什么规则分片」变成一次显式配置。
 *
 * <h2>为什么不再复用资源库的连接</h2>
 * 物品表与资源库（{@code resource}，只读配置）不是同一个库。混用连接意味着物品表的读写会跟
 * 配置查询抢同一个池，而两者的延迟敏感度完全不同：配置查询慢一点没人发现，
 * 库存写入排队会直接表现为玩家操作卡住。
 *
 * <h2>路由由组合根决定，不再是一个配置项</h2>
 * <ul>
 *   <li><b>生产（组合根传了 {@code UserDbRouteTable} 来源）</b>：固定按玩家 id 的十进制区号前缀落
 *       {@code user_z<originZoneId>}（{@link ZoneUserShardRouter}）。此时 {@code url} <b>可以不配</b>
 *       —— 本进程不为单库开池；</li>
 *   <li><b>测试 / 工具（无参 {@link #loadConfigured()}）</b>：单库单表，{@link #KEY_URL} 必填。</li>
 * </ul>
 *
 * <p><b>{@code routingMode} 已退出（2026-12-12）</b>：它描述的是部署形态而不是模块特性，
 * 物品与邮箱各写一次只会漂移（一个配了、一个没配 = 邮件进分片、物品进单库）。
 * 配置里仍写它时<b>启动期失败</b>并说明生产固定 {@code zone-prefix} —— 静默忽略会让部署方
 * 以为还在按它分片。</p>
 *
 * <p><b>{@code dbGroup} 模式已退出（2026-12-04）</b>：它把「玩家落哪个库」交给工作区库组的
 * 分片算法，而单人读写、全量扫描、区服路由已经统一到 {@code UserDbRouteTable}。
 * 留着两套说法就是「读 A 库、写 B 库」的来源。配置里仍写 {@code dbGroup} 时<b>启动期失败</b>
 * 并指名改用 {@code zone-prefix}（由组合根固定）。
 *
 * <h2>默认不配 = 不提供库存服务</h2>
 * 不设 {@link #CONFIG_PATH_PROPERTY} 时 {@link #loadConfigured()} 返回空 ——
 * 单服开发环境不一定有这张表。此时物品相关的入站操作会明确回
 * {@code ITEM_STORE_NOT_CONFIGURED}，而不是「没这个操作」或空背包。
 *
 * <p><b>配了就必须有效</b>：文件不存在、缺 {@code url}（单库模式）、或写了已退出的键
 * （{@code dbGroup} / {@code routingMode}），一律在启动期抛，并列出已知键。
 *
 * <p><b>生命周期</b>：实例持有连接池，用完必须 {@link #close()}；池由
 * {@link HikariPools} 创建，参数语义见其注释。
 */
public final class ItemStoreConfig implements AutoCloseable {

    /**
     * 配置文件路径的系统属性名。
     *
     * <p><b>为什么公开</b>：部署方按它设 {@code -D}、使用手册按它写。写成包内可见会逼出
     * 第二份字符串字面量，而漂移的表现是「设了没生效」。
     */
    public static final String CONFIG_PATH_PROPERTY = "com.zyd.game.itemStoreConfigPath";

    /** 业务 XML 里的路径键（{@code msConfig.xml}）；只在 {@code -D} 未设时生效。 */
    static final String XML_KEY_CONFIG_PATH = "ItemStoreConfigPath";

    static final String KEY_URL = "url";

    static final String KEY_USER = "user";

    static final String KEY_PASSWORD = "password";

    static final String KEY_DRIVER = "driver";

    /**
     * 已退出的过渡期键（{@code dbGroup}）。
     *
     * <p>保留常量只为「配了就响亮失败」这条判据：它出现在 {@link #KNOWN_KEYS} 里，
     * 所以报错信息能指出「这个键还在、但它已经不生效」。新部署不要再写它。
     */
    static final String KEY_DB_GROUP = "dbGroup";

    /**
     * 已退出的过渡期键（{@code routingMode}，2026-12-12）。
     *
     * <p>保留常量只为「配了就响亮失败」这条判据：它出现在 {@link #KNOWN_KEYS} 里，
     * 所以报错信息能指出「这个键还在、但它已经不生效」。新部署不要再写它。
     */
    static final String KEY_ROUTING_MODE = "routingMode";

    /** 已退出的取值（只用于报错文案）。 */
    static final String ROUTING_ZONE_PREFIX = "zone-prefix";

    static final Set<String> KNOWN_KEYS = new LinkedHashSet<>(
            java.util.List.of(KEY_URL, KEY_USER, KEY_PASSWORD, KEY_DRIVER, KEY_DB_GROUP, KEY_ROUTING_MODE));

    /** {@code null} 表示本进程没有单库池（zone-prefix 且未配 url）。 */
    private final HikariDataSource dataSource;

    private final Jdbc jdbc;

    /** {@code zone-prefix} 模式下的路由表来源；其它模式为 {@code null}。 */
    private final Supplier<UserDbRouteTable> zoneRouteTableSupplier;

    private ItemStoreConfig(HikariDataSource dataSource, Jdbc jdbc,
                            Supplier<UserDbRouteTable> zoneRouteTableSupplier) {
        this.dataSource = dataSource;
        this.jdbc = jdbc;
        this.zoneRouteTableSupplier = zoneRouteTableSupplier;
    }

    /** 不带区服拓扑的版本（{@code zone-prefix} 模式会在启动期抛，见类注释）。 */
    public static Optional<ItemStoreConfig> loadConfigured() {
        return loadConfigured(null);
    }

    /**
     * 按系统属性读取配置。
     *
     * @param zoneRouteTableSupplier 组合根传入时固定走 {@code zone-prefix}（生产）；
     *                               为 {@code null} 时是单库模式（测试 / 工具）
     * @return 已建池的配置；未设 {@link #CONFIG_PATH_PROPERTY} 时为空
     * @throws IllegalStateException 路径已设但文件不存在、缺 {@code url}（单库模式）、
     *                               或写了已退出的键（{@code dbGroup} / {@code routingMode}）
     */
    public static Optional<ItemStoreConfig> loadConfigured(Supplier<UserDbRouteTable> zoneRouteTableSupplier) {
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
                throw new IllegalStateException("物品库配置 " + CONFIG_PATH_PROPERTY + "=" + path
                        + " 指向的文件不存在；改对路径，或删掉这一项（生产按资源库自动连）");
            }
            try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                properties.load(reader);
            } catch (java.io.IOException e) {
                throw new UncheckedIOException("读不了物品库配置：" + file, e);
            }
        }
        // 不支持的键：配了就响亮失败，不能静默忽略（那会让部署方以为还按它分片）。
        String retiredRoutingMode = properties.getProperty(KEY_ROUTING_MODE);
        if (retiredRoutingMode != null && !retiredRoutingMode.isBlank()) {
            throw new IllegalStateException("物品库配置里不支持 " + KEY_ROUTING_MODE + "="
                    + retiredRoutingMode.trim() + "：玩家资产库按 userId 的区号前缀落 user_z<originZoneId>"
                    + "（由组合根固定），单库只用于测试。删掉这一行即可；已知键 " + KNOWN_KEYS);
        }
        boolean zonePrefix = zoneRouteTableSupplier != null;
        String url = properties.getProperty(KEY_URL);
        if ((url == null || url.isBlank()) && !zonePrefix) {
            throw new IllegalStateException("物品库配置缺 " + KEY_URL + "（已知键 " + KNOWN_KEYS
                    + "）；单库模式没有 url 就不知道该连哪个库，不能猜一个默认值");
        }
        // 放在建池之前：配置已作废时不该先开一个连接池再把它扔掉。
        String groupName = properties.getProperty(KEY_DB_GROUP);
        if (groupName != null && !groupName.isBlank()) {
            throw new IllegalStateException("物品库配置里不支持 " + KEY_DB_GROUP + "=" + groupName.trim()
                    + "：玩家资产库按 userId 的区号前缀落 user_z<originZoneId>（由组合根固定，"
                    + "见 UserDbRouteTable）。删掉 " + KEY_DB_GROUP + " 这一行即可；已知键 " + KNOWN_KEYS);
        }
        HikariDataSource dataSource = null;
        Jdbc jdbc = null;
        if (url != null && !url.isBlank()) {
            dataSource = HikariPools.create(url,
                    properties.getProperty(KEY_USER),
                    properties.getProperty(KEY_PASSWORD),
                    properties.getProperty(KEY_DRIVER),
                    null,
                    "user-item");
            jdbc = new Jdbc(dataSource);
        }
        return Optional.of(new ItemStoreConfig(dataSource, jdbc, zonePrefix ? zoneRouteTableSupplier : null));
    }

    /**
     * 为某张玩家资产表构造路由。
     *
     * <p><b>为什么按表名分别构造而不是共用一个</b>：目标标识里带表名（同库不同表不能合成一条语句），
     * 而 {@link ZoneUserShardRouter} 的表名是构造参数。共用会让流水被聚到「物品」那个目标键上。
     *
     * @param tableName 全小写下划线的表名（{@code user_item} / {@code user_item_ledger} /
     *                  {@code user_item_command}）
     */
    public UserShardRouter routerFor(String tableName) {
        if (zoneRouteTableSupplier != null) {
            return new ZoneUserShardRouter(zoneRouteTableSupplier, DbManager.getInstance()::asSqlExecutor, tableName);
        }
        if (jdbc == null) {
            throw new IllegalStateException("<ItemStoreConfig> 单库模式没有连接：请配 " + KEY_URL);
        }
        return new SingleUserShardRouter(jdbc, "item." + tableName);
    }

    /**
     * <b>余额表的快照数据源</b>：组合根把它交给 {@code SnapshotStore} 构造缓存仓储。
     *
     * <p><b>为什么返回数据源而不是仓储</b>：仓储（{@link SnapshotItemStore}）需要缓存与版本，
     * 而缓存的生命周期属于进程（要注册刷库、关服排空），不属于配置对象。
     * 配置只回答「怎么连、怎么路由」。
     */
    public com.zyd.game.misc.storage.snapshot.SnapshotSource<Long, ItemSnapshot> snapshotSource() {
        return new ItemSnapshotSource(routerFor("user_item"));
    }

    /**
     * <b>单库连接</b>：只给组合根与单库用例用。
     *
     * <p><b>为什么还暴露</b>：单库部署下审计流水与命令记录曾与余额共用这一个池。
     * 现在它们统一走 {@link #routerFor(String)}（<b>仍然共用同一个池</b>，只是经路由取），
     * 业务代码不要再拿它：仓储接口才是边界。
     *
     * @throws IllegalStateException {@code zone-prefix} 模式且未配 {@code url}（本进程没有单库池）
     */
    public Jdbc jdbc() {
        if (jdbc == null) {
            throw new IllegalStateException("<ItemStoreConfig> 当前是 " + ROUTING_ZONE_PREFIX
                    + " 模式且未配 " + KEY_URL + "，本进程没有单库连接");
        }
        return jdbc;
    }

    @Override
    public void close() {
        if (dataSource != null) {
            dataSource.close();
        }
    }
}
