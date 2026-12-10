package com.zyd.game.gameserver.warzone;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

/**
 * <b>游戏服侧的战区配置</b>：从一份 properties 文件读出「连哪个发布服务、拉哪个用途、多久刷一次」。
 *
 * <p><b>定位</b>：内部实现，由 {@link WarZoneGameModule#startIfConfigured} 使用；单独成类是为了让
 * 「键名 / 默认值 / 校验」能被用例直接钉住 —— 这几项配错的表现都是「服务起来了，但活动里没有战区」，
 * 而日志里只有一行 refresh 失败，很难定位到是配置问题。
 *
 * <p><b>为什么用系统属性指向一份独立文件，而不是写入 {@code msConfig.xml}</b>：那份 XML 是外部侧的业务配置，
 * 键名与解析规则都由 {@code AppConfig} 冻结（要逐键与外部侧等价）。战区是自有模块，键表由我们自己定，
 * 混进去会让「哪些键属于谁」变模糊。代价是部署多一个 {@code -D}，这条写进了
 * {@code mainserver/docs/own-engine-deployment.md}。
 *
 * <p><b>默认关闭</b>：{@link #CONFIG_PATH_PROPERTY} 未设置 = 不启动战区模块（只打一行 INFO）。
 * 理由与仓库「加密能力默认关闭」同一条：升级一次部署不该因为少配一个键就起不来。
 *
 * <p><b>键表</b>（未知键一律报错，避免拼错的键静默落到默认值）：
 * <ul>
 *   <li>{@code purpose}（必填）—— 用途，必须与发布侧一致；</li>
 *   <li>{@code host} / {@code port}（必填）—— 发布服务的 gRPC 地址；</li>
 *   <li>{@code refreshIntervalMs}（默认 30000）—— 刷新间隔；必须为正 ——
 *       不提供「只在启动时拉一次」，那会让节点在版本切换后一直用旧版本且不报错；</li>
 *   <li>{@code deadlineMs}（默认 5000）—— 单次 RPC 超时。</li>
 * </ul>
 *
 * <p><b>并发</b>：不可变记录，可跨线程共享。
 */
public record WarZoneGameConfig(String purpose, String host, int port, long refreshIntervalMs, long deadlineMs) {

    /**
     * 配置文件的系统属性名。
     *
     * <p><b>为什么公开</b>：部署方要按这个名字设 {@code -D}，部署文档与探针要按它写；
     * 写成包内可见会逼出第二份字符串字面量，而漂移的表现是「设了没生效」。
     */
    public static final String CONFIG_PATH_PROPERTY = "com.zyd.game.warzone.gameConfigPath";

    static final String KEY_PURPOSE = "purpose";

    static final String KEY_HOST = "host";

    static final String KEY_PORT = "port";

    static final String KEY_REFRESH_INTERVAL_MS = "refreshIntervalMs";

    static final String KEY_DEADLINE_MS = "deadlineMs";

    static final long DEFAULT_REFRESH_INTERVAL_MS = 30_000L;

    static final long DEFAULT_DEADLINE_MS = 5_000L;

    static final Set<String> KNOWN_KEYS = new LinkedHashSet<>(List.of(
            KEY_PURPOSE, KEY_HOST, KEY_PORT, KEY_REFRESH_INTERVAL_MS, KEY_DEADLINE_MS));

    public WarZoneGameConfig {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(host, "host");
        if (purpose.isBlank()) {
            throw new IllegalArgumentException("purpose 不能为空");
        }
        if (host.isBlank()) {
            throw new IllegalArgumentException("host 不能为空");
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("port 越界（1..65535）：" + port);
        }
        if (refreshIntervalMs <= 0) {
            throw new IllegalArgumentException("refreshIntervalMs 必须为正：" + refreshIntervalMs);
        }
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("deadlineMs 必须为正：" + deadlineMs);
        }
    }

    /**
     * 按系统属性读配置。
     *
     * @return 未配置（属性为空）时返回 {@link Optional#empty()}；配置了但读不出/不合法时<b>抛</b>
     * @throws IllegalArgumentException 配置非法（消息里带文件路径与全部问题）
     * @throws UncheckedIOException     文件读不了
     */
    public static Optional<WarZoneGameConfig> loadConfigured() {
        String path = System.getProperty(CONFIG_PATH_PROPERTY);
        if (path == null || path.isBlank()) {
            return Optional.empty();
        }
        Path file = Path.of(path);
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException("读不了战区配置 " + file.toAbsolutePath().normalize()
                    + "（来自 -D" + CONFIG_PATH_PROPERTY + "=" + path + "）", e);
        }
        return Optional.of(parse(properties, file));
    }

    /**
     * 解析并校验。
     *
     * <p>一次报出<b>全部</b>问题（缺键、值非法），而不是遇到第一个就抛：
     * 改一行、重启一次、每次只被告知下一个错，是配置类工具最消耗耐心的形态。
     *
     * @param properties 已读入的配置
     * @param source     配置文件路径（只用于报错定位；不读它）
     * @return 校验通过的配置
     * @throws IllegalArgumentException 有任何缺键或非法值
     */
    public static WarZoneGameConfig parse(Properties properties, Path source) {
        Objects.requireNonNull(properties, "properties");
        Objects.requireNonNull(source, "source");

        List<String> problems = new ArrayList<>();
        for (String key : properties.stringPropertyNames()) {
            if (!KNOWN_KEYS.contains(key)) {
                problems.add("不认识的键「" + key + "」（拼错了？已知键：" + String.join(" / ", KNOWN_KEYS) + "）");
            }
        }

        String purpose = required(properties, KEY_PURPOSE, problems);
        String host = required(properties, KEY_HOST, problems);
        Integer port = requiredInt(properties, KEY_PORT, problems);
        Long refreshIntervalMs = optionalLong(properties, KEY_REFRESH_INTERVAL_MS, DEFAULT_REFRESH_INTERVAL_MS,
                problems);
        Long deadlineMs = optionalLong(properties, KEY_DEADLINE_MS, DEFAULT_DEADLINE_MS, problems);

        if (port != null && (port <= 0 || port > 65535)) {
            problems.add("「" + KEY_PORT + "」越界（1..65535）：" + port);
        }
        if (refreshIntervalMs != null && refreshIntervalMs <= 0) {
            problems.add("「" + KEY_REFRESH_INTERVAL_MS + "」必须为正：" + refreshIntervalMs);
        }
        if (deadlineMs != null && deadlineMs <= 0) {
            problems.add("「" + KEY_DEADLINE_MS + "」必须为正：" + deadlineMs);
        }

        if (!problems.isEmpty()) {
            StringBuilder text = new StringBuilder("战区配置有 ").append(problems.size())
                    .append(" 处问题（文件：").append(source.toAbsolutePath().normalize()).append("）：");
            for (String problem : problems) {
                text.append(System.lineSeparator()).append("  - ").append(problem);
            }
            throw new IllegalArgumentException(text.toString());
        }
        return new WarZoneGameConfig(purpose, host, port, refreshIntervalMs, deadlineMs);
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
        return value == null ? null : parseInt(key, value, problems);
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

    private static Integer parseInt(String key, String value, List<String> problems) {
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            problems.add("「" + key + "」=「" + value + "」不是整数");
            return null;
        }
    }
}
