package com.zyd.game.gameserver.observation;

import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.actor.ActorPermitExpansion;
import com.zyd.game.actor.ActorPermitExpansionListener;
import com.zyd.game.actor.ActorRuntimeMonitor;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.gameserver.config.RuntimeSettings;
import com.zyd.game.gameserver.config.tables.ConfigSnapshotSources;
import com.zyd.game.gameserver.db.crypto.PwdCrypt;
import com.zyd.game.gameserver.zone.NodeIdConfig;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.pool.HikariPools;
import com.zyd.game.misc.observation.permit.JdbcPermitExpansionEventStore;
import com.zyd.game.misc.observation.permit.PermitExpansionEvent;
import com.zyd.game.misc.observation.permit.PermitExpansionEventWriter;

/**
 * <b>额度扩容事实的落库配置</b>：连 {@code platform_gm} 库，把
 * {@link ActorPermitExpansionListener} 的事件异步批量写进
 * {@code actor_permit_expansion_log}（表见 {@code db/schema/13-platform_gm.schema.sql}）。
 *
 * <h2>默认不配 = 不落库</h2>
 * 不设 {@link #CONFIG_PATH_PROPERTY} 时不连库、不注册监听器：本地开发不一定有 GM 库，
 * 而「这个部署没有 GM 联动」是一个可解释的状态（日志里会说明一句）。
 * <b>配了就必须有效</b>：文件不存在、缺 {@code url}、键写错，一律在启动期抛并列出已知键 ——
 * 静默降级会让人以为「扩容事件在落库」，实际一条都没有。
 *
 * <h2>为什么单独一个连接池，不复用物品 / 邮箱库</h2>
 * 那条链路是玩家分片（{@code user_z<originZoneId>}），本链路是运营库（{@code platform_gm}）。
 * 混用会让「GM 库连不上」波及玩家资产写入 —— 而这条链路的全部价值只是观测。
 * 代价是多一个池；这也是它与 {@code MailStoreConfig} 分开的同一个理由。
 *
 * <h2>关闭顺序</h2>
 * {@link #close()} 先停写入器（尽量写完，超时上限见 {@code PermitExpansionEventWriter}），
 * 再注销监听器、最后关池 —— 反过来会出现「监听器还在，池已经关了」的空窗。
 *
 * <p><b>并发</b>：监听器在本进程的周期上报线程上被调用（默认 60 秒一次）；
 * {@link PermitExpansionEventWriter#append} 线程安全且永不阻塞。
 */
public final class ActorPermitExpansionLogConfig implements AutoCloseable {

    /**
     * 配置文件路径的系统属性名。
     *
     * <p><b>为什么公开</b>：部署方按它设 {@code -D}，使用手册按它写。写成包内可见会逼出
     * 第二份字符串字面量，而漂移的表现是「设了没生效」。
     */
    public static final String CONFIG_PATH_PROPERTY = "com.zyd.game.permitExpansionLogConfigPath";

    static final String KEY_URL = "url";

    static final String KEY_USER = "user";

    static final String KEY_PASSWORD = "password";

    static final String KEY_DRIVER = "driver";

    /** 节点标识：写进 {@code NodeId} 列，用于「是哪个节点扩的容」。 */
    static final String KEY_NODE_ID = "nodeId";

    static final Set<String> KNOWN_KEYS = new LinkedHashSet<>(
            java.util.List.of(KEY_URL, KEY_USER, KEY_PASSWORD, KEY_DRIVER, KEY_NODE_ID));

    /**
     * 业务 XML 的配置键（{@code msConfig.xml}）：只在 {@code -D} 未设时生效。
     * <b>没有「启用开关」</b>：是否启用由组合根是否注册本扩展决定，配置只给参数。
     */
    static final String XML_KEY_URL = "PermitExpansionLogUrl";

    static final String XML_KEY_USER = "PermitExpansionLogUser";

    static final String XML_KEY_PASSWORD = "PermitExpansionLogPassword";

    static final String XML_KEY_NODE_ID = "PermitExpansionLogNodeId";

    private final HikariDataSource dataSource;

    private final PermitExpansionEventWriter writer;

    private final String nodeId;

    private final ActorPermitExpansionListener listener;

    private ActorPermitExpansionLogConfig(
            HikariDataSource dataSource,
            PermitExpansionEventWriter writer,
            String nodeId
    ) {
        this.dataSource = dataSource;
        this.writer = writer;
        this.nodeId = nodeId;
        this.listener = this::onExpanded;
    }

    /**
     * 按系统属性读取配置并启动写入器；未设属性时返回空（不连库、不注册监听）。
     *
     * <p>{@code -D} 未设时读业务 XML 的参数：{@code url} 未配则按 {@code Resource_URL} 推导
     * {@code platform_gm}（同实例换库名），账号/口令沿用 {@code Resource_*}，节点 id 回落
     * {@code NodeId}。开发环境因此不需要任何 {@code -D}。
     *
     * @throws IllegalStateException 路径已设但文件不存在、缺 {@code url}、或有未知键
     */
    public static Optional<ActorPermitExpansionLogConfig> loadConfigured() {
        String path = System.getProperty(CONFIG_PATH_PROPERTY);
        if (path == null || path.isBlank()) {
            return loadFromXml();
        }
        Path file = Path.of(path.trim());
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("扩容落库配置 " + CONFIG_PATH_PROPERTY + "=" + path
                    + " 指向的文件不存在；要么改对路径，要么去掉这个 -D（那样本进程不落库扩容事件）");
        }
        Properties properties = new Properties();
        try (var reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (java.io.IOException e) {
            throw new UncheckedIOException("读不了扩容落库配置：" + file, e);
        }
        for (String key : properties.stringPropertyNames()) {
            if (!KNOWN_KEYS.contains(key)) {
                throw new IllegalStateException("扩容落库配置里有不认识的键 " + key
                        + "（已知键 " + KNOWN_KEYS + "）：写错键名会让那一项静默不生效，所以这里直接失败");
            }
        }
        String url = properties.getProperty(KEY_URL);
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("扩容落库配置缺 " + KEY_URL + "（" + file
                    + "）：已设置 " + CONFIG_PATH_PROPERTY + " 就必须给出平台运营库（platform_gm）的连接串；"
                    + "不想落库就删掉那个 -D");
        }
        return Optional.of(start(url.trim(),
                trimOrEmpty(properties.getProperty(KEY_USER)),
                trimOrEmpty(properties.getProperty(KEY_PASSWORD)),
                properties.getProperty(KEY_DRIVER),
                trimOrEmpty(properties.getProperty(KEY_NODE_ID))));
    }

    /**
     * 业务 XML 入口：只取参数，不判断「是否启用」（那由组合根是否注册本扩展决定）。
     *
     * <p>{@code url} 未配时从资源库连接推导 {@code platform_gm}；推导不出来就明确失败，
     * 而不是静默不落库（那样 GM 会以为记录是连续的）。
     */
    private static Optional<ActorPermitExpansionLogConfig> loadFromXml() {
        String url = RuntimeSettings.xmlValue(XML_KEY_URL).orElse(null);
        if (url == null) {
            String resourceUrl = RuntimeSettings.xmlValue("Resource_URL").orElse(null);
            url = ConfigSnapshotSources.platformGmUrl(resourceUrl);
            if (url == null) {
                throw new IllegalStateException("扩容落库推导不出 "
                        + "platform_gm 的连接：msConfig.xml 里没有 " + XML_KEY_URL
                        + "，资源库连接 " + (resourceUrl == null ? "也未配置" : "形态不认识（" + resourceUrl + "）")
                        + "。请显式配 " + XML_KEY_URL + " 或 Resource_URL");
            }
        }
        String user = RuntimeSettings.xmlValue(XML_KEY_USER)
                .orElseGet(() -> RuntimeSettings.xmlValue("Resource_User").orElse(""));
        String password = RuntimeSettings.xmlValue(XML_KEY_PASSWORD)
                .orElseGet(ActorPermitExpansionLogConfig::resourcePassword);
        String nodeId = RuntimeSettings.xmlValue(XML_KEY_NODE_ID)
                .orElseGet(() -> NodeIdConfig.configured().isPresent()
                        ? Integer.toString(NodeIdConfig.configured().getAsInt()) : "");
        return Optional.of(start(url, user, password, null, nodeId));
    }

    /** 资源库口令（与 {@code ServerLauncher} 同一口径：支持 PwdCrypt 密文）。 */
    private static String resourcePassword() {
        String password = RuntimeSettings.xmlValue("Resource_Password").orElse("");
        if (password.isEmpty()
                || !Boolean.parseBoolean(RuntimeSettings.xmlValue("Resource_CipherPwd").orElse("false"))) {
            return password;
        }
        try {
            return PwdCrypt.decrypt(password);
        } catch (RuntimeException e) {
            throw new IllegalStateException("<ActorPermitExpansionLog> Resource_Password 解不开："
                    + "Resource_CipherPwd=true 但口令不是 PwdCrypt 的密文格式", e);
        }
    }

    private static ActorPermitExpansionLogConfig start(String url,
                                                       String user,
                                                       String password,
                                                       String driver,
                                                       String nodeId) {
        HikariDataSource dataSource = HikariPools.create(url, user, password, driver,
                null, "actor-permit-expansion");
        PermitExpansionEventWriter writer = PermitExpansionEventWriter.create(
                new JdbcPermitExpansionEventStore(new Jdbc(dataSource)),
                message -> EngineLogger.defaultLog.warn(message));
        ActorPermitExpansionLogConfig config = new ActorPermitExpansionLogConfig(dataSource, writer, nodeId);
        ActorRuntimeMonitor.setPermitExpansionListener(config.listener);
        EngineLogger.defaultLog.info(
                "<ActorPermitExpansionLog> 扩容事件落库已启用，table={}, nodeId={}, flushIntervalMs={}",
                JdbcPermitExpansionEventStore.TABLE, nodeId.isEmpty() ? "(空)" : nodeId,
                PermitExpansionEventWriter.DEFAULT_FLUSH_INTERVAL_MS);
        return config;
    }

    /**
     * 监听器回调：把 actor 的事件翻成中性行并入队。<b>不做任何 I/O</b>（写库在写入器线程上）。
     * <p>
     * 这个方法会在周期上报线程上被同步调用，所以它只允许做「字段拷贝 + 入队」。
     */
    private void onExpanded(ActorPermitExpansion expansion) {
        // 2026-12-10：扩容目标从「类型额度」改为「lane 窗口」。
        // 落库表沿用既有列（module / profile / from_permit / to_permit / max_permits），
        // 语义映射为：module = lane 名、profile = lane 名、permit 字段 = 窗口前后值、
        // max_permits = windowMax。改列名要迁移既有数据，本期不动表结构。
        String laneName = expansion.lane() == null ? "" : expansion.lane().name();
        writer.append(new PermitExpansionEvent(
                System.currentTimeMillis(),
                nodeId,
                laneName,
                laneName,
                expansion.fromWindow(),
                expansion.toWindow(),
                expansion.deniedInWindow(),
                expansion.windowMax()
        ));
    }

    /** 写入器已落库的行数（观测/排障用）。 */
    public long written() {
        return writer.written();
    }

    /** 写入器已丢弃的行数（队列满 / 写库长期失败）。大于 0 表示 GM 侧记录会缺。 */
    public long dropped() {
        return writer.dropped();
    }

    /**
     * 停止落库：先注销监听器（不再收到新事件），再关写入器（尽量写完），最后关池。
     */
    @Override
    public void close() {
        ActorRuntimeMonitor.setPermitExpansionListener(null);
        long droppedBefore = writer.dropped();
        writer.close();
        if (writer.dropped() > droppedBefore) {
            EngineLogger.defaultLog.warn("<ActorPermitExpansionLog> 关闭时有扩容事件未写完，dropped={}",
                    writer.dropped());
        }
        dataSource.close();
    }

    private static String trimOrEmpty(String value) {
        return value == null ? "" : value.trim();
    }
}
