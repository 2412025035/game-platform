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
 * <b>「按用户投递」的候选对端与超时</b>：决定本进程问不到本地时，还要按什么顺序问哪些服。
 *
 * <h2>为什么是「候选」而不是「用户位置表」</h2>
 * 按用户投递<b>不维护</b>第二套「这个用户在哪台机器」的状态：那正是旧 userjob 的机器位置表，
 * 已经随外部依赖退出删掉。这里只给<b>部署拓扑</b>（哪个区在哪台服）与「可能要问的服」清单；
 * 用户此刻在哪个区，读的是登录时已经写进 Redis 的既有位置（{@code sloc_}），不是新建的表。
 *
 * <h2>路由由拓扑自动推导（2026-12-02 起，Stage 5 A3）</h2>
 * 「这个玩家在哪个进程」不再需要运维手填「区 → 机器」表：玩家 id 自带十进制区号前缀，
 * 区号 → 合服单元 → {@code ZoneUnit.NodeId} → {@code nodeconfig.peerHostPort} 全部来自拓扑快照
 * （见 {@code peer.ZoneUserCallRouter}）。本类只保留三件事：<b>可选候选清单</b>（解析不出位置时按顺序问）、
 * <b>单次超时</b>、<b>互调口令</b>。
 *
 * <h2>默认关闭</h2>
 * 不设 {@link #CONFIG_PATH_PROPERTY} 且拓扑里没有节点目录 = 只问本地（单服部署的常态）。
 * 配了就必须生效：键名写错、端口非法、超时非正一律<b>启动期抛</b>并一次报出全部问题。
 *
 * <h2>口令</h2>
 * 互调层本身没有鉴权（内网信任）。配了 {@code token} 时：
 * <ul>
 *   <li>入站 {@code user.call.kickOut} 会校验它（不匹配回 {@code REJECTED/BAD_TOKEN}）；</li>
 *   <li>出站调用每次都带上它。</li>
 * </ul>
 * 不配 = 不校验，与跨服互调同级别；生产多服部署<b>建议配</b>。
 *
 * @param peers      候选对端 {@code host:port}（去重、保序）；<b>空</b> = 解析不出位置时报
 *                   {@code UNKNOWN_LOCATION}，不广播
 * @param deadlineMs 单次调用超时（必须为正：不提供「无限等」）
 * @param token      入站校验 / 出站携带的口令；空串 = 不校验
 */
public record UserCallConfig(List<String> peers, long deadlineMs, String token) {

    /**
     * 什么都没配时的默认值：没有候选、2 秒超时、不校验口令。
     *
     * <p><b>用途</b>：拓扑可用时即使没有配置文件也要能自动路由 —— 那条路径需要一个
     * 提供超时与口令的实例，而「没有配置文件」不该等于「不能跨进程」。
     */
    public static UserCallConfig defaults() {
        return new UserCallConfig(List.of(), DEFAULT_DEADLINE_MS, "");
    }

    /**
     * 配置文件路径的系统属性名。
     *
     * <p><b>为什么公开</b>：部署方按它设 {@code -D}、使用手册按它写。写成包内可见会逼出
     * 第二份字符串字面量，而漂移的表现是「设了没生效」。
     */
    public static final String CONFIG_PATH_PROPERTY = "com.zyd.game.peer.userCallConfigPath";

    static final String KEY_PEERS = "peers";

    static final String KEY_DEADLINE_MS = "deadlineMs";

    static final String KEY_TOKEN = "token";

    /** 业务 XML 里的同名开关（{@code msConfig.xml}）；只在 {@code -D} 未设时生效。 */
    static final String XML_KEY_PEERS = "PeerUserCallPeers";

    static final String XML_KEY_DEADLINE_MS = "PeerUserCallDeadlineMs";

    static final String XML_KEY_TOKEN = "PeerUserCallToken";

    static final Set<String> KNOWN_KEYS = new LinkedHashSet<>(List.of(KEY_PEERS, KEY_DEADLINE_MS, KEY_TOKEN));

    /**
     * 缺省单台超时。
     *
     * <p>按用户投递是<b>顺序</b>问各台的（对端数量是「几台到几十台」），所以最坏耗时是
     * 「候选数 × 本值」。2 秒来自广播同一份经验：一次踢人是内存操作，正常几十毫秒内就有结论；
     * 2 秒还没回来说明那台服有问题，继续等只会让 GM 转圈。
     */
    public static final long DEFAULT_DEADLINE_MS = 2_000L;

    public UserCallConfig {
        peers = peers == null ? List.of() : List.copyOf(peers);
        token = token == null ? "" : token.trim();
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("deadlineMs 必须为正（不提供「无限等」）：" + deadlineMs);
        }
    }

    /**
     * 是否有<b>显式候选清单</b>（解析不出位置时按顺序问的那些）。
     *
     * <p><b>它不再是「能不能跨进程」的判据</b>：跨进程能力由拓扑决定（有节点目录就能自动推导）。
     * 本值只说明「解析失败时还有没有兜底候选」。
     */
    public boolean hasFallbackPeers() {
        return !peers.isEmpty();
    }

    /** 是否要求入站调用带口令（也是出站是否携带口令的判据）。 */
    public boolean tokenRequired() {
        return !token.isEmpty();
    }

    /**
     * 按系统属性读配置；{@code -D} 未设时回落到业务 XML（{@code PeerUserCall*} 三个键）。
     *
     * @return 未配置时为空
     * @throws IllegalArgumentException 配置了但不合法
     * @throws UncheckedIOException     文件读不了
     */
    public static Optional<UserCallConfig> loadConfigured() {
        String path = System.getProperty(CONFIG_PATH_PROPERTY);
        if (path == null || path.isBlank()) {
            Properties fromXml = RuntimeSettings.fromXml(
                    KEY_PEERS, XML_KEY_PEERS,
                    KEY_DEADLINE_MS, XML_KEY_DEADLINE_MS,
                    KEY_TOKEN, XML_KEY_TOKEN);
            if (fromXml.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(parse(fromXml, "业务 XML（PeerUserCall*）"));
        }
        Path file = Path.of(path);
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException("读不了按用户投递的配置 " + file.toAbsolutePath().normalize()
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
    public static UserCallConfig parse(Properties properties, Path source) {
        return parse(properties, source.toAbsolutePath().normalize().toString());
    }

    /** 同上，{@code source} 只用于报错定位。 */
    private static UserCallConfig parse(Properties properties, String source) {
        List<String> problems = new ArrayList<String>();
        for (String key : properties.stringPropertyNames()) {
            if (!KNOWN_KEYS.contains(key)) {
                problems.add("不认识的键「" + key + "」（拼错了？已知键：" + String.join(" / ", KNOWN_KEYS) + "）");
            }
        }
        List<String> peers = parsePeers(properties.getProperty(KEY_PEERS), problems);
        long deadlineMs = parseDeadline(properties.getProperty(KEY_DEADLINE_MS), problems);
        if (!problems.isEmpty()) {
            StringBuilder text = new StringBuilder("按用户投递的配置有 ").append(problems.size())
                    .append(" 处问题（来源：").append(source).append("）：");
            for (String problem : problems) {
                text.append(System.lineSeparator()).append("  - ").append(problem);
            }
            throw new IllegalArgumentException(text.toString());
        }
        return new UserCallConfig(peers, deadlineMs, properties.getProperty(KEY_TOKEN));
    }

    private static List<String> parsePeers(String value, List<String> problems) {
        if (value == null || value.isBlank()) {
            // 没有 peers = 只问本地（单服部署）。这不是错误：本地优先本来就是这条链路的第一级。
            return List.of();
        }
        List<String> peers = new ArrayList<String>();
        for (String raw : value.split(",")) {
            String peer = raw.trim();
            if (peer.isEmpty()) {
                continue;
            }
            String problem = peerProblem(peer);
            if (problem != null) {
                problems.add("对端「" + peer + "」" + problem);
                continue;
            }
            if (!peers.contains(peer)) {
                peers.add(peer);
            }
        }
        if (peers.isEmpty()) {
            // 写了 peers 却一个有效的都没有：拼错了，不能当成「只问本地」静默放过。
            problems.add("「" + KEY_PEERS + "」里没有任何有效的 host:port（只问本地请把这一行删掉）");
        }
        return peers;
    }

    /** @return 问题描述；{@code null} = 合法的 {@code host:port} */
    private static String peerProblem(String peer) {
        int colon = peer.lastIndexOf(':');
        if (colon <= 0 || colon == peer.length() - 1) {
            return "不是 host:port 形式";
        }
        String host = peer.substring(0, colon).trim();
        String portText = peer.substring(colon + 1).trim();
        if (host.isEmpty()) {
            return "缺少主机";
        }
        try {
            int port = Integer.parseInt(portText);
            if (port <= 0 || port > 65535) {
                return "端口越界（1..65535）：" + port;
            }
        } catch (NumberFormatException e) {
            return "端口不是整数：" + portText;
        }
        return null;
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
