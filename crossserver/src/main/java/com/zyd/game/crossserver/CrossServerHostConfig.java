package com.zyd.game.crossserver;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;

import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.CrossNodeStatus;
import com.zyd.game.rpc.match.MatchCalls;

/**
 * 跨服宿主进程的配置（properties）。
 *
 * <p><b>哪些键必须显式给</b>：{@code nodeId}（租约与承载归属的稳定标识）、{@code purposes}
 * （本进程装哪些玩法）、{@code control.host}/{@code control.port}（控制面）、
 * {@code listenPort}（对外 gRPC）、{@code advertiseHost}（让控制面与调用方找得到自己）。
 * 这些都没有「合理默认值」——猜一个的后果是「节点注册到了错的地址」，而现象是调用方一直
 * {@code NOT_OWNER} 或连接超时。
 *
 * <p><b>为什么不认识的键一律报错</b>：可选键拼错（例如 {@code leaseTTLMs}）会静默落到默认值，
 * 表现为「改了没生效」；而租约时长配错会直接决定故障接管要等多久。
 *
 * <p><b>回源地址（{@code gameServer.*}）也在这一份配置里</b>：{@code gameServer.zone.<zoneId>=host:port}
 * 与可选的 {@code gameServer.default}。它们<b>同样是严格校验</b>的（zoneId 非整数 / 漏端口 / 端口越界
 * 都在启动期报错）—— 静默忽略的表现是「某个区服的结算永远回源失败」，日志里只有
 * {@code crossserver.gateway.unreachable}，很难指向配置写错。
 *
 * <p><b>匹配队列的 Redis 键（{@code matchQueue.redis.*}）</b>：启用 {@code ddz-match} 时必填
 * （{@code ddz-match} 模块由 {@code ServiceLoader} 无参构造，读宿主导出的系统属性建队列）。
 * 缺 host / port 时启动期直接报错 —— 静默表现为「所有入队被拒 {@code MATCH_STORE_UNAVAILABLE}」。
 *
 * <p><b>房间票据的 Redis 键（{@code ticket.redis.*}）</b>：可选；缺省回落到 {@code matchQueue.redis.*}
 * （同一个 Redis 实例）。两者皆无时 {@code ddz-room} 仍可启动并服务路径 A（只凭 {@code leaseEpoch}），
 * 带票请求明确回 {@code TICKET_UNAVAILABLE}。显式配了但缺 host / port 成对给出时启动期报错。
 *
 * <p><b>指标出口（{@code metrics.port} / {@code metrics.bindAddress}）</b>：可选，端口默认 0 = 关闭
 * （不监听任何端口）；配了才起只读 {@code GET /metrics}，绑定地址默认 {@code 127.0.0.1}（指标无鉴权，
 * 跨机抓取时显式改内网地址并由防火墙限定来源）。
 *
 * <p><b>并发</b>：不可变记录。
 */
public record CrossServerHostConfig(String nodeId, CrossNodeRole role, Set<String> nodePools, Set<String> purposes,
                                    int listenPort, String advertiseHost, String controlHost, int controlPort,
                                    long deadlineMs, long leaseTtlMs, long renewIntervalMs, long fenceLeadMs,
                                    Map<Integer, GameServerEndpoint> gameServers,
                                    GameServerEndpoint defaultGameServer, MatchQueueRedis matchQueueRedis,
                                    TicketRedis ticketRedis, int metricsPort, String metricsBindAddress,
                                    Path source) {

    /**
     * 匹配队列 Redis 的建池参数（{@code matchQueue.redis.host/port/db}）。
     *
     * @param host 主机
     * @param port 端口（1..65535）
     * @param db   逻辑库编号（≥0，默认 0）
     */
    public record MatchQueueRedis(String host, int port, int db) {

        public MatchQueueRedis {
            Objects.requireNonNull(host, "host");
            if (host.isBlank()) {
                throw new IllegalArgumentException("matchQueue.redis.host 不能为空");
            }
            if (port <= 0 || port > 65535) {
                throw new IllegalArgumentException("matchQueue.redis.port 越界（1..65535）：" + port);
            }
            if (db < 0) {
                throw new IllegalArgumentException("matchQueue.redis.db 不能为负：" + db);
            }
        }
    }

    /**
     * 房间票据 Redis 的建池参数（{@code ticket.redis.host/port/db}）。
     *
     * @param host 主机
     * @param port 端口（1..65535）
     * @param db   逻辑库编号（≥0，默认 0）
     */
    public record TicketRedis(String host, int port, int db) {

        public TicketRedis {
            Objects.requireNonNull(host, "host");
            if (host.isBlank()) {
                throw new IllegalArgumentException("ticket.redis.host 不能为空");
            }
            if (port <= 0 || port > 65535) {
                throw new IllegalArgumentException("ticket.redis.port 越界（1..65535）：" + port);
            }
            if (db < 0) {
                throw new IllegalArgumentException("ticket.redis.db 不能为负：" + db);
            }
        }
    }

    static final String KEY_NODE_ID = "nodeId";

    static final String KEY_ROLE = "role";

    static final String KEY_NODE_POOLS = "nodePools";

    static final String KEY_PURPOSES = "purposes";

    static final String KEY_LISTEN_PORT = "listenPort";

    static final String KEY_ADVERTISE_HOST = "advertiseHost";

    static final String KEY_CONTROL_HOST = "control.host";

    static final String KEY_CONTROL_PORT = "control.port";

    static final String KEY_DEADLINE_MS = "deadlineMs";

    static final String KEY_LEASE_TTL_MS = "leaseTtlMs";

    static final String KEY_RENEW_INTERVAL_MS = "renewIntervalMs";

    static final String KEY_FENCE_LEAD_MS = "fenceLeadMs";

    /** 回源地址表的键前缀：{@code gameServer.zone.<zoneId>=host:port}。 */
    static final String PREFIX_GAME_SERVER_ZONE = "gameServer.zone.";

    /** 未列出的区服用它：{@code gameServer.default=host:port}。 */
    static final String KEY_GAME_SERVER_DEFAULT = "gameServer.default";

    static final String KEY_MATCH_REDIS_HOST = "matchQueue.redis.host";

    static final String KEY_MATCH_REDIS_PORT = "matchQueue.redis.port";

    static final String KEY_MATCH_REDIS_DB = "matchQueue.redis.db";

    static final String KEY_TICKET_REDIS_HOST = "ticket.redis.host";

    static final String KEY_TICKET_REDIS_PORT = "ticket.redis.port";

    static final String KEY_TICKET_REDIS_DB = "ticket.redis.db";

    static final String KEY_METRICS_PORT = "metrics.port";

    static final String KEY_METRICS_BIND_ADDRESS = "metrics.bindAddress";

    /** metrics 默认绑定回环：指标无鉴权，不默认暴露到公网网卡。 */
    static final String DEFAULT_METRICS_BIND_ADDRESS = "127.0.0.1";

    static final Set<String> KNOWN_KEYS = new LinkedHashSet<>(List.of(
            KEY_NODE_ID, KEY_ROLE, KEY_NODE_POOLS, KEY_PURPOSES, KEY_LISTEN_PORT, KEY_ADVERTISE_HOST,
            KEY_CONTROL_HOST, KEY_CONTROL_PORT, KEY_DEADLINE_MS, KEY_LEASE_TTL_MS, KEY_RENEW_INTERVAL_MS,
            KEY_FENCE_LEAD_MS, KEY_GAME_SERVER_DEFAULT, KEY_MATCH_REDIS_HOST, KEY_MATCH_REDIS_PORT,
            KEY_MATCH_REDIS_DB, KEY_TICKET_REDIS_HOST, KEY_TICKET_REDIS_PORT, KEY_TICKET_REDIS_DB,
            KEY_METRICS_PORT, KEY_METRICS_BIND_ADDRESS));

    static final long DEFAULT_DEADLINE_MS = 5_000L;

    static final long DEFAULT_LEASE_TTL_MS = 15_000L;

    static final long DEFAULT_RENEW_INTERVAL_MS = 5_000L;

    static final long DEFAULT_FENCE_LEAD_MS = 2_000L;

    public CrossServerHostConfig {
        Objects.requireNonNull(nodeId, "nodeId");
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(nodePools, "nodePools");
        Objects.requireNonNull(purposes, "purposes");
        Objects.requireNonNull(advertiseHost, "advertiseHost");
        Objects.requireNonNull(controlHost, "controlHost");
        Objects.requireNonNull(source, "source");
        if (nodeId.isBlank()) {
            throw new IllegalArgumentException("nodeId 不能为空");
        }
        if (purposes.isEmpty()) {
            throw new IllegalArgumentException("purposes 不能为空：一个什么都不装的跨服进程没有用途");
        }
        if (listenPort < 0 || listenPort > 65535) {
            throw new IllegalArgumentException("listenPort 越界（0..65535）：" + listenPort);
        }
        if (advertiseHost.isBlank()) {
            throw new IllegalArgumentException("advertiseHost 不能为空（调用方与控制面要能连到本进程）");
        }
        if (controlHost.isBlank()) {
            throw new IllegalArgumentException("control.host 不能为空");
        }
        if (controlPort <= 0 || controlPort > 65535) {
            throw new IllegalArgumentException("control.port 越界（1..65535）：" + controlPort);
        }
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("deadlineMs 必须为正：" + deadlineMs);
        }
        if (leaseTtlMs <= 0) {
            throw new IllegalArgumentException("leaseTtlMs 必须为正：" + leaseTtlMs);
        }
        if (renewIntervalMs <= 0) {
            throw new IllegalArgumentException("renewIntervalMs 必须为正：" + renewIntervalMs);
        }
        if (fenceLeadMs <= 0) {
            throw new IllegalArgumentException("fenceLeadMs 必须为正：" + fenceLeadMs);
        }
        if (fenceLeadMs >= leaseTtlMs) {
            throw new IllegalArgumentException("fenceLeadMs(" + fenceLeadMs + ") 必须小于 leaseTtlMs("
                    + leaseTtlMs + ")：否则「提前自裁」永远晚于控制面判定过期");
        }
        if (renewIntervalMs >= leaseTtlMs) {
            throw new IllegalArgumentException("renewIntervalMs(" + renewIntervalMs + ") 必须小于 leaseTtlMs("
                    + leaseTtlMs + ")：否则一次正常抖动就会让租约过期");
        }
        if (metricsPort < 0 || metricsPort > 65535) {
            throw new IllegalArgumentException("metrics.port 越界（0..65535，0 = 关闭）：" + metricsPort);
        }
        if (metricsBindAddress == null || metricsBindAddress.isBlank()) {
            throw new IllegalArgumentException("metrics.bindAddress 不能为空（默认 " + DEFAULT_METRICS_BIND_ADDRESS + "）");
        }
        metricsBindAddress = metricsBindAddress.trim();
        nodePools = Set.copyOf(nodePools);
        purposes = Set.copyOf(purposes);
        gameServers = Map.copyOf(gameServers);
    }

    /** 回源游戏服的地址表（{@code zoneId → host:port}）。 */
    public GameServerEndpoints endpoints() {
        return GameServerEndpoints.of(gameServers, defaultGameServer);
    }

    /** 组装注册用的节点信息。{@code generation} 由宿主在启动时取控制面确认值。 */
    public CrossNodeInfo nodeInfo(long generation, int advertisedPort) {
        return new CrossNodeInfo(nodeId, role, CrossNodeStatus.UP, nodePools, purposes, 1, advertiseHost,
                advertisedPort, generation);
    }

    /** 从文件读。 */
    public static CrossServerHostConfig load(Path file) {
        Objects.requireNonNull(file, "file");
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException("读不了跨服配置 " + file.toAbsolutePath().normalize(), e);
        }
        return parse(properties, file);
    }

    /** 解析并一次报出全部问题。 */
    public static CrossServerHostConfig parse(Properties properties, Path source) {
        Objects.requireNonNull(properties, "properties");
        Objects.requireNonNull(source, "source");
        List<String> problems = new ArrayList<>();
        for (String key : properties.stringPropertyNames()) {
            if (!KNOWN_KEYS.contains(key) && !key.startsWith(PREFIX_GAME_SERVER_ZONE)) {
                problems.add("不认识的键「" + key + "」（拼错了？已知键：" + String.join(" / ", KNOWN_KEYS)
                        + " / " + PREFIX_GAME_SERVER_ZONE + "<zoneId>）");
            }
        }

        String nodeId = required(properties, KEY_NODE_ID, problems);
        String purposesRaw = required(properties, KEY_PURPOSES, problems);
        String advertiseHost = required(properties, KEY_ADVERTISE_HOST, problems);
        String controlHost = required(properties, KEY_CONTROL_HOST, problems);
        Integer controlPort = requiredInt(properties, KEY_CONTROL_PORT, problems);
        Integer listenPort = requiredInt(properties, KEY_LISTEN_PORT, problems);
        String roleRaw = optionalText(properties, KEY_ROLE, CrossNodeRole.PRIMARY.name());
        String nodePoolsRaw = optionalText(properties, KEY_NODE_POOLS, "");
        Long deadlineMs = optionalLong(properties, KEY_DEADLINE_MS, DEFAULT_DEADLINE_MS, problems);
        Long leaseTtlMs = optionalLong(properties, KEY_LEASE_TTL_MS, DEFAULT_LEASE_TTL_MS, problems);
        Long renewIntervalMs = optionalLong(properties, KEY_RENEW_INTERVAL_MS, DEFAULT_RENEW_INTERVAL_MS, problems);
        Long fenceLeadMs = optionalLong(properties, KEY_FENCE_LEAD_MS, DEFAULT_FENCE_LEAD_MS, problems);
        // 回源地址表必须在这里解析：它也会往 problems 里加问题，写在下面对 problems 的检查之后
        // 就等于「配错了也不报错」——实测踩到：gameServer.zone.1=10.0.1.1（漏端口）会静默通过，
        // 现象是这个区服的结算永远回源失败。
        Map<Integer, GameServerEndpoint> gameServers = gameServers(properties, problems);
        GameServerEndpoint defaultGameServer = defaultGameServer(properties, problems);
        Set<String> purposes = csv(purposesRaw);
        MatchQueueRedis matchQueueRedis = matchQueueRedis(properties, purposes, problems);
        TicketRedis ticketRedis = ticketRedis(properties, matchQueueRedis, problems);
        Integer metricsPort = optionalInt(properties, KEY_METRICS_PORT, 0, problems);
        if (metricsPort != null && (metricsPort < 0 || metricsPort > 65535)) {
            problems.add("「" + KEY_METRICS_PORT + "」越界（0..65535，0 = 关闭）：" + metricsPort);
        }
        String metricsBindAddress = optionalText(properties, KEY_METRICS_BIND_ADDRESS,
                DEFAULT_METRICS_BIND_ADDRESS);

        CrossNodeRole role = null;
        try {
            role = CrossNodeRole.valueOf(roleRaw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            problems.add("「" + KEY_ROLE + "」只能是 PRIMARY / STANDBY：" + roleRaw);
        }
        if (listenPort != null && (listenPort < 0 || listenPort > 65535)) {
            problems.add("「" + KEY_LISTEN_PORT + "」越界（0..65535，0 = 系统分配）：" + listenPort);
        }
        if (controlPort != null && (controlPort <= 0 || controlPort > 65535)) {
            problems.add("「" + KEY_CONTROL_PORT + "」越界（1..65535）：" + controlPort);
        }

        if (!problems.isEmpty()) {
            StringBuilder text = new StringBuilder("跨服配置有 ").append(problems.size()).append(" 处问题（文件：")
                    .append(source.toAbsolutePath().normalize()).append("）：");
            for (String problem : problems) {
                text.append(System.lineSeparator()).append("  - ").append(problem);
            }
            throw new IllegalArgumentException(text.toString());
        }
        return new CrossServerHostConfig(nodeId, role, csv(nodePoolsRaw), purposes, listenPort, advertiseHost,
                controlHost, controlPort, deadlineMs, leaseTtlMs, renewIntervalMs, fenceLeadMs, gameServers,
                defaultGameServer, matchQueueRedis, ticketRedis, metricsPort == null ? 0 : metricsPort,
                metricsBindAddress, source);
    }

    /**
     * 解析房间票据 Redis（{@code ticket.redis.host/port/db}）。
     *
     * <p>没配 {@code ticket.redis.*} 时回落到 {@code matchQueue.redis.*}（同一 Redis 实例即可满足
     * 匹配队列与票据）；两个都没配返回 {@code null}（路径 A 仍可用，带票请求明确回
     * {@code TICKET_UNAVAILABLE}）。显式配了但只给一半时报错，不静默回落。
     */
    private static TicketRedis ticketRedis(Properties properties, MatchQueueRedis matchQueueRedis,
                                           List<String> problems) {
        String host = optionalText(properties, KEY_TICKET_REDIS_HOST, "").trim();
        String portText = optionalText(properties, KEY_TICKET_REDIS_PORT, "").trim();
        String dbText = optionalText(properties, KEY_TICKET_REDIS_DB, "").trim();
        boolean anyGiven = !host.isEmpty() || !portText.isEmpty() || !dbText.isEmpty();
        if (!anyGiven) {
            if (matchQueueRedis == null) {
                return null;
            }
            return new TicketRedis(matchQueueRedis.host(), matchQueueRedis.port(), matchQueueRedis.db());
        }
        if (host.isEmpty()) {
            problems.add("缺少「" + KEY_TICKET_REDIS_HOST + "」：配了 ticket.redis 端口就要配 host");
            return null;
        }
        if (portText.isEmpty()) {
            problems.add("缺少「" + KEY_TICKET_REDIS_PORT + "」：配了 ticket.redis host 就要配 port");
            return null;
        }
        Integer port = parseInt(portText, KEY_TICKET_REDIS_PORT, problems);
        Integer db = dbText.isEmpty() ? Integer.valueOf(0) : parseInt(dbText, KEY_TICKET_REDIS_DB, problems);
        if (port == null || db == null) {
            return null;
        }
        if (port <= 0 || port > 65535) {
            problems.add("「" + KEY_TICKET_REDIS_PORT + "」越界（1..65535）：" + port);
            return null;
        }
        if (db < 0) {
            problems.add("「" + KEY_TICKET_REDIS_DB + "」不能为负：" + db);
            return null;
        }
        return new TicketRedis(host, port, db);
    }

    /**
     * 解析匹配队列 Redis（{@code matchQueue.redis.host/port/db}）。
     *
     * <p><b>为什么启用 {@code ddz-match} 时必须配</b>：匹配模块由 {@code ServiceLoader} 无参构造，
     * 拿不到配置对象；缺 Redis 时它会退化成「所有入队被拒」，现象是玩家点了匹配永远是「匹配服务
     * 暂不可用」。在启动期把这段配置问题说清楚，比运行期看日志好定位。
     */
    private static MatchQueueRedis matchQueueRedis(Properties properties, Set<String> purposes,
                                                   List<String> problems) {
        String host = optionalText(properties, KEY_MATCH_REDIS_HOST, "").trim();
        String portText = optionalText(properties, KEY_MATCH_REDIS_PORT, "").trim();
        String dbText = optionalText(properties, KEY_MATCH_REDIS_DB, "").trim();
        boolean matchEnabled = purposes.contains(MatchCalls.PURPOSE);
        boolean anyGiven = !host.isEmpty() || !portText.isEmpty() || !dbText.isEmpty();
        if (host.isEmpty() && portText.isEmpty()) {
            if (matchEnabled) {
                problems.add("启用了 purpose「" + MatchCalls.PURPOSE + "」但没有配匹配队列 Redis："
                        + "缺少「" + KEY_MATCH_REDIS_HOST + "」与「" + KEY_MATCH_REDIS_PORT + "」"
                        + "（缺了运行期会拒绝所有入队）");
            } else if (anyGiven) {
                problems.add("只配了 matchQueue.redis.db 没配 host / port：「" + KEY_MATCH_REDIS_HOST + "」与「"
                        + KEY_MATCH_REDIS_PORT + "」必须成对给");
            }
            return null;
        }
        if (host.isEmpty()) {
            problems.add("缺少「" + KEY_MATCH_REDIS_HOST + "」：配了 port 就要配 host");
            return null;
        }
        if (portText.isEmpty()) {
            problems.add("缺少「" + KEY_MATCH_REDIS_PORT + "」：配了 host 就要配 port");
            return null;
        }
        Integer port = parseInt(portText, KEY_MATCH_REDIS_PORT, problems);
        Integer db = dbText.isEmpty() ? Integer.valueOf(0) : parseInt(dbText, KEY_MATCH_REDIS_DB, problems);
        if (port == null || db == null) {
            return null;
        }
        if (port <= 0 || port > 65535) {
            problems.add("「" + KEY_MATCH_REDIS_PORT + "」越界（1..65535）：" + port);
            return null;
        }
        if (db < 0) {
            problems.add("「" + KEY_MATCH_REDIS_DB + "」不能为负：" + db);
            return null;
        }
        return new MatchQueueRedis(host, port, db);
    }

    private static Integer parseInt(String raw, String key, List<String> problems) {
        try {
            return Integer.valueOf(raw);
        } catch (NumberFormatException e) {
            problems.add("「" + key + "」=「" + raw + "」不是整数");
            return null;
        }
    }

    /**
     * 解析 {@code gameServer.zone.<zoneId>=host:port}。
     *
     * <p>值不合法（不是 host:port / 端口越界 / zoneId 不是整数）都记成 problem 而不是忽略：
     * 忽略的后果是「这台跨服对那个区服永远回源失败」，而现象是收件箱里没东西、日志里只有
     * UNREACHABLE —— 很难指向配置写错。
     */
    private static Map<Integer, GameServerEndpoint> gameServers(Properties properties, List<String> problems) {
        Map<Integer, GameServerEndpoint> byZone = new LinkedHashMap<>();
        for (String key : properties.stringPropertyNames()) {
            if (!key.startsWith(PREFIX_GAME_SERVER_ZONE)) {
                continue;
            }
            String zoneText = key.substring(PREFIX_GAME_SERVER_ZONE.length()).trim();
            int zoneId;
            try {
                zoneId = Integer.parseInt(zoneText);
            } catch (NumberFormatException e) {
                problems.add("「" + key + "」里的 zoneId 不是整数：「" + zoneText + "」");
                continue;
            }
            if (zoneId <= 0) {
                problems.add("「" + key + "」里的 zoneId 必须为正：" + zoneId);
                continue;
            }
            try {
                byZone.put(zoneId, GameServerEndpoint.parse(properties.getProperty(key)));
            } catch (IllegalArgumentException e) {
                problems.add("「" + key + "」=「" + properties.getProperty(key) + "」不合法：" + e.getMessage());
            }
        }
        return byZone;
    }

    private static GameServerEndpoint defaultGameServer(Properties properties, List<String> problems) {
        String raw = properties.getProperty(KEY_GAME_SERVER_DEFAULT);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return GameServerEndpoint.parse(raw);
        } catch (IllegalArgumentException e) {
            problems.add("「" + KEY_GAME_SERVER_DEFAULT + "」=「" + raw + "」不合法：" + e.getMessage());
            return null;
        }
    }

    private static Set<String> csv(String raw) {
        Set<String> values = new LinkedHashSet<>();
        if (raw == null) {
            return values;
        }
        for (String token : raw.split(",")) {
            String value = token.trim();
            if (!value.isEmpty()) {
                values.add(value);
            }
        }
        return values;
    }

    private static String required(Properties properties, String key, List<String> problems) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            problems.add("缺少必填键「" + key + "」");
            return null;
        }
        return value.trim();
    }

    private static Integer requiredInt(Properties properties, String key, List<String> problems) {
        String value = required(properties, key, problems);
        if (value == null) {
            return null;
        }
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            problems.add("「" + key + "」=「" + value + "」不是整数");
            return null;
        }
    }

    private static String optionalText(Properties properties, String key, String fallback) {
        String value = properties.getProperty(key);
        return value == null ? fallback : value.trim();
    }

    private static Long optionalLong(Properties properties, String key, long fallback, List<String> problems) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException e) {
            problems.add("「" + key + "」=「" + value + "」不是整数");
            return null;
        }
    }

    private static Integer optionalInt(Properties properties, String key, int fallback, List<String> problems) {
        Long value = optionalLong(properties, key, fallback, problems);
        if (value == null) {
            return null;
        }
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            problems.add("「" + key + "」=「" + value + "」超出整数范围");
            return null;
        }
        return value.intValue();
    }
}
