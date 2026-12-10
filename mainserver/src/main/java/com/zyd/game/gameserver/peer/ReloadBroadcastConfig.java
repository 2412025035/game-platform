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

/**
 * <b>「配置刷新广播」的对端清单与鉴权</b>：决定本进程刷新配置后要不要通知别的服、通知谁。
 *
 * <p><b>为什么用一份独立 properties，而不是复用跨服/互调的那几份</b>：广播的收件人清单与
 * 「这台服连哪个跨服」「本进程监听哪个端口」是两件事。混在一份配置里，改收件人就要动
 * 互调端口那一份，而那份配错会让整台服不接受互调调用 —— 代价完全不成比例。
 *
 * <p><b>默认关闭</b>：不设 {@link #CONFIG_PATH_PROPERTY} = 既不发起也不接受广播（单服部署的常态）。
 * 与仓库「加密能力默认关闭」同一条：升级一次部署不该因为少配一个键就起不来。
 * 配了就必须生效 —— 键名写错、端口非法一律<b>启动期抛</b>并指名问题。
 *
 * <p><b>配了这个文件 = 参与广播网络（接受别人的通知）</b>；{@code peers} 只决定<b>要不要扇出</b>。
 * 这两件事必须分开：星形扇出里绝大多数节点是<b>叶子</b> —— 它们只需要被通知，
 * 收件人清单里没有它们，于是它们没有理由配 {@code peers}。若把「有 peers」当成「接受入站」的前提，
 * 叶子节点就收不到任何广播（对端会看到 {@code UNSUPPORTED}，与「根本没写这个操作」长得一样）。
 *
 * <p><b>{@code token} 是可选的</b>：互调层（{@code PeerCallServer}）目前<b>没有任何鉴权</b>，
 * 与跨服互调同级别（内网信任）。配了 {@code token} 时入站处理器会校验它，
 * 于是「谁能让我们刷新配置」从「能连到这个端口的人」收窄成「知道口令的人」。
 * 默认不配是为了不让升级卡住，但生产多服部署<b>建议配</b> —— 这条写在使用手册里。
 *
 * @param peers     要通知的对端 {@code host:port}（去重、保序）；<b>空 = 只收不发</b>（叶子节点）
 * @param deadlineMs 单次调用超时（必须为正：不提供「无限等」）
 * @param token     入站校验用的口令；空串 = 不校验
 */
public record ReloadBroadcastConfig(List<String> peers, long deadlineMs, String token) {

    /**
     * 配置文件路径的系统属性名。
     *
     * <p><b>为什么公开</b>：部署方要按这个名字设 {@code -D}，使用手册要按它写；
     * 写成包内可见会逼出第二份字符串字面量，而漂移的表现是「设了没生效」。
     */
    public static final String CONFIG_PATH_PROPERTY = "com.zyd.game.peer.reloadBroadcastConfigPath";

    static final String KEY_PEERS = "peers";

    static final String KEY_DEADLINE_MS = "deadlineMs";

    static final String KEY_TOKEN = "token";

    static final Set<String> KNOWN_KEYS = new LinkedHashSet<>(List.of(KEY_PEERS, KEY_DEADLINE_MS, KEY_TOKEN));

    /** 缺省超时：广播是运维动作，2 秒足够覆盖一次「重读两张小表」，而不会让 GM 一直转圈。 */
    public static final long DEFAULT_DEADLINE_MS = 2_000L;

    public ReloadBroadcastConfig {
        peers = peers == null ? List.of() : List.copyOf(peers);
        token = token == null ? "" : token.trim();
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("deadlineMs 必须为正（不提供「无限等」）：" + deadlineMs);
        }
    }

    /**
     * 是否真的要扇出（清单为空 = 只收不发）。
     *
     * <p><b>它不表示「本进程参不参与广播网络」</b>：只要配置文件存在，入站操作就会登记 ——
     * 叶子节点（只被通知）与发起方的区别只有 {@code peers}。
     */
    public boolean enabled() {
        return !peers.isEmpty();
    }

    /** 是否要求入站调用带口令。 */
    public boolean tokenRequired() {
        return !token.isEmpty();
    }

    /**
     * 按系统属性读配置。
     *
     * @return 未配置（属性为空）时为空
     * @throws IllegalArgumentException 配置了但不合法
     * @throws UncheckedIOException     文件读不了
     */
    public static Optional<ReloadBroadcastConfig> loadConfigured() {
        String path = System.getProperty(CONFIG_PATH_PROPERTY);
        if (path == null || path.isBlank()) {
            return Optional.empty();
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
        List<String> problems = new ArrayList<String>();
        for (String key : properties.stringPropertyNames()) {
            if (!KNOWN_KEYS.contains(key)) {
                problems.add("不认识的键「" + key + "」（拼错了？已知键：" + String.join(" / ", KNOWN_KEYS) + "）");
            }
        }
        List<String> peers = parsePeers(properties.getProperty(KEY_PEERS), problems);
        long deadlineMs = parseDeadline(properties.getProperty(KEY_DEADLINE_MS), problems);
        if (!problems.isEmpty()) {
            StringBuilder text = new StringBuilder("配置刷新广播的配置有 ").append(problems.size())
                    .append(" 处问题（文件：").append(source.toAbsolutePath().normalize()).append("）：");
            for (String problem : problems) {
                text.append(System.lineSeparator()).append("  - ").append(problem);
            }
            throw new IllegalArgumentException(text.toString());
        }
        return new ReloadBroadcastConfig(peers, deadlineMs, properties.getProperty(KEY_TOKEN));
    }

    private static List<String> parsePeers(String value, List<String> problems) {
        if (value == null || value.isBlank()) {
            // 没有 peers = 叶子节点：接受别人的通知，但自己不扇出（星形里绝大多数节点就是这样）。
            return List.of();
        }
        List<String> peers = new ArrayList<String>();
        for (String raw : value.split(",")) {
            String peer = raw.trim();
            if (peer.isEmpty()) {
                continue;
            }
            int colon = peer.lastIndexOf(':');
            if (colon <= 0 || colon == peer.length() - 1) {
                problems.add("对端「" + peer + "」不是 host:port 形式");
                continue;
            }
            String host = peer.substring(0, colon).trim();
            String portText = peer.substring(colon + 1).trim();
            if (host.isEmpty()) {
                problems.add("对端「" + peer + "」缺少主机");
                continue;
            }
            try {
                int port = Integer.parseInt(portText);
                if (port <= 0 || port > 65535) {
                    problems.add("对端「" + peer + "」的端口越界（1..65535）：" + port);
                    continue;
                }
            } catch (NumberFormatException e) {
                problems.add("对端「" + peer + "」的端口不是整数：" + portText);
                continue;
            }
            if (!peers.contains(peer)) {
                peers.add(peer);
            }
        }
        if (peers.isEmpty()) {
            // 写了 peers 却一个有效的都没有：是拼错了，不能当成「叶子节点」静默放过。
            problems.add("「" + KEY_PEERS + "」里没有任何有效的 host:port（只收不发请把这一行删掉）");
        }
        return peers;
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
