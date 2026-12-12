package com.zyd.game.gameserver.peer;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

import com.zyd.game.gameserver.config.RuntimeSettings;

/**
 * <b>「配置刷新广播」的超时与鉴权</b>：只描述<b>怎么调</b>，不描述<b>调谁</b>。
 *
 * <p><b>为什么收件人清单不在这里</b>：对端地址是部署数据，资源库 {@code nodeconfig} 里每个节点
 * 一行（{@code peerHostPort}）。再让人手抄一份清单，只会带来「配了但配错」——
 * 而配错的表现是「广播回 ok=0 failed=0」或「一台都没通知到」，从日志里看不出是清单写空了
 * 还是地址写坏了。要临时只通知某几台，走 GM 命令的显式参数（{@code reload_config broadcast node=3}），
 * 那是运维动作，不该沉到静态配置里。
 *
 * <p><b>配置是可选的</b>：一份都不配时用默认超时、不校验口令 —— 单服部署与「先上线、以后再加
 * 口令」都不需要额外动作。配了就必须生效：键名写错、超时非法一律<b>启动期抛</b>并指名问题。
 *
 * <p><b>{@code token} 是可选的</b>：互调层（{@code PeerCallServer}）目前<b>没有任何鉴权</b>，
 * 与跨服互调同级别（内网信任）。配了 {@code token} 时入站处理器会校验它，
 * 于是「谁能让我们刷新配置」从「能连到这个端口的人」收窄成「知道口令的人」。
 * 生产多服部署<b>建议配</b> —— 这条写在使用手册里。
 *
 * @param deadlineMs 单次调用超时（必须为正：不提供「无限等」）
 * @param token      入站校验用的口令；空串 = 不校验
 */
public record ReloadBroadcastConfig(long deadlineMs, String token) {

    /**
     * 配置文件路径的系统属性名。
     *
     * <p><b>为什么公开</b>：部署方要按这个名字设 {@code -D}，使用手册要按它写；
     * 写成包内可见会逼出第二份字符串字面量，而漂移的表现是「设了没生效」。
     */
    public static final String CONFIG_PATH_PROPERTY = "com.zyd.game.peer.reloadBroadcastConfigPath";

    static final String KEY_DEADLINE_MS = "deadlineMs";

    static final String KEY_TOKEN = "token";

    /** 业务 XML 里的同名键（{@code msConfig.xml}）；只在 {@code -D} 未设时生效。 */
    static final String XML_KEY_DEADLINE_MS = "PeerReloadBroadcastDeadlineMs";

    static final String XML_KEY_TOKEN = "PeerReloadBroadcastToken";

    /** 已移除的键：配了就响亮失败（静默忽略会让部署方以为还在按它扇出）。 */
    static final String RETIRED_KEY_PEERS = "peers";

    static final String RETIRED_XML_KEY_PEERS = "PeerReloadBroadcastPeers";

    static final Set<String> KNOWN_KEYS =
            new LinkedHashSet<>(List.of(KEY_DEADLINE_MS, KEY_TOKEN));

    /** 缺省超时：广播是运维动作，2 秒足够覆盖一次「重读两张小表」，而不会让 GM 一直转圈。 */
    public static final long DEFAULT_DEADLINE_MS = 2_000L;

    public ReloadBroadcastConfig {
        token = token == null ? "" : token.trim();
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("deadlineMs 必须为正（不提供「无限等」）：" + deadlineMs);
        }
    }

    /** 默认值：不配配置时用它（生产与单服同一条路径）。 */
    public static ReloadBroadcastConfig defaults() {
        return new ReloadBroadcastConfig(DEFAULT_DEADLINE_MS, "");
    }

    /** 是否要求入站调用带口令。 */
    public boolean tokenRequired() {
        return !token.isEmpty();
    }

    /**
     * 按系统属性读配置；{@code -D} 未设时回落到业务 XML（{@code PeerReloadBroadcast*} 两个键）。
     *
     * @return 未配置时为空（用 {@link #defaults()}）
     * @throws IllegalArgumentException 配置了但不合法
     * @throws UncheckedIOException     文件读不了
     */
    public static Optional<ReloadBroadcastConfig> loadConfigured() {
        String path = System.getProperty(CONFIG_PATH_PROPERTY);
        if (path == null || path.isBlank()) {
            rejectRetiredXmlKey();
            Properties fromXml = RuntimeSettings.fromXml(
                    KEY_DEADLINE_MS, XML_KEY_DEADLINE_MS,
                    KEY_TOKEN, XML_KEY_TOKEN);
            if (fromXml.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(parse(fromXml, "业务 XML（PeerReloadBroadcast*）"));
        }
        Path file = Path.of(path);
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException("读不了配置刷新广播的配置 " + file.toAbsolutePath().normalize()
                    + "（来自 -D" + CONFIG_PATH_PROPERTY + "=" + path + "）", e);
        }
        return Optional.of(parse(properties, file));
    }

    /**
     * 解析并校验：一次报出<b>全部</b>问题（改一个键重启一次是最慢的排查方式）。
     *
     * @param properties 已读入的配置
     * @param source     配置文件路径（只用于报错定位）
     */
    public static ReloadBroadcastConfig parse(Properties properties, Path source) {
        return parse(properties, source.toAbsolutePath().normalize().toString());
    }

    /** 同上，{@code source} 只用于报错定位。 */
    private static ReloadBroadcastConfig parse(Properties properties, String source) {
        List<String> problems = new ArrayList<String>();
        for (String key : properties.stringPropertyNames()) {
            if (RETIRED_KEY_PEERS.equals(key)) {
                problems.add("「peers」已不再从配置读取：对端清单来自资源库 nodeconfig"
                        + "（每个节点一行，字段 peerHostPort）；要临时只通知某几台，用 GM 命令 "
                        + "reload_config broadcast node=<id>[,<id>]");
                continue;
            }
            if (!KNOWN_KEYS.contains(key)) {
                problems.add("不认识的键「" + key + "」（拼错了？已知键：" + String.join(" / ", KNOWN_KEYS) + "）");
            }
        }
        long deadlineMs = parseDeadline(properties.getProperty(KEY_DEADLINE_MS), problems);
        if (!problems.isEmpty()) {
            StringBuilder text = new StringBuilder("配置刷新广播的配置有 ").append(problems.size())
                    .append(" 处问题（来源：").append(source).append("）：");
            for (String problem : problems) {
                text.append(System.lineSeparator()).append("  - ").append(problem);
            }
            throw new IllegalArgumentException(text.toString());
        }
        return new ReloadBroadcastConfig(deadlineMs, properties.getProperty(KEY_TOKEN));
    }

    private static void rejectRetiredXmlKey() {
        if (RuntimeSettings.xmlValue(RETIRED_XML_KEY_PEERS).isPresent()) {
            throw new IllegalArgumentException("msConfig.xml 里的 " + RETIRED_XML_KEY_PEERS
                    + " 已不再使用：对端清单来自资源库 nodeconfig（每个节点一行，字段 peerHostPort），"
                    + "删掉这一项即可；要临时只通知某几台，用 GM 命令 reload_config broadcast node=<id>");
        }
    }

    private static long parseDeadline(String value, List<String> problems) {
        if (value == null || value.isBlank()) {
            return DEFAULT_DEADLINE_MS;
        }
        try {
            long deadlineMs = Long.parseLong(value.trim());
            if (deadlineMs <= 0) {
                problems.add("「" + KEY_DEADLINE_MS + "」必须为正（不提供「无限等」）：" + deadlineMs);
            }
            return deadlineMs;
        } catch (NumberFormatException e) {
            problems.add("「" + KEY_DEADLINE_MS + "」=「" + value + "」不是整数");
            return DEFAULT_DEADLINE_MS;
        }
    }
}
