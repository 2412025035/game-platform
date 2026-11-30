package com.zyd.game.rpc.crossserver;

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
 * <b>跨服进程的配置</b>：连哪个发布服务、钉哪个版本、自己监听哪个端口。
 *
 * <p><b>定位</b>：内部实现，只被 {@link CrossServerProcess} 使用；单独成类是为了让
 * 「键名 / 默认值 / 校验」能被用例直接钉住 —— 这些配错的表现都是「进程起来了，但每个请求都失败」。
 *
 * <p><b>为什么固定版本是必填</b>：跨服一旦按某个版本开局就不该换（换了就是「同一活动跨版本」）。
 * 给它一个默认值（例如「取最新」）等于把「按版本启动」变成「按当前启动」，
 * 而那正是 `WarZoneCrossServerRole` 明确拒绝的退化。
 *
 * <p><b>键表</b>（未知键一律报错，避免拼错的键静默落到默认值）：
 * <ul>
 *   <li>{@code purpose}（必填）—— 用途，必须与发布侧一致；一个进程只服务一个用途；</li>
 *   <li>{@code publishHost} / {@code publishPort}（必填）—— 发布服务的 gRPC 地址（取战区快照）；</li>
 *   <li>{@code pinnedVersion}（必填）—— 要固定的版本号；必须为正；</li>
 *   <li>{@code listenPort}（必填）—— 本进程监听的 gRPC 端口；{@code 0} = 由系统分配（READY 行会报实际端口）；</li>
 *   <li>{@code deadlineMs}（默认 5000）—— 单次 RPC 超时。</li>
 * </ul>
 *
 * <p><b>并发</b>：不可变记录，可跨线程共享。
 */
public record CrossServerProcessConfig(String purpose, String publishHost, int publishPort, long pinnedVersion,
                                       int listenPort, long deadlineMs) {

    /** 配置文件的系统属性名（部署方按它设 {@code -D} 或传 {@code --config}）。 */
    public static final String CONFIG_PATH_PROPERTY = "com.zyd.game.crossserver.configPath";

    static final String KEY_PURPOSE = "purpose";

    static final String KEY_PUBLISH_HOST = "publishHost";

    static final String KEY_PUBLISH_PORT = "publishPort";

    static final String KEY_PINNED_VERSION = "pinnedVersion";

    static final String KEY_LISTEN_PORT = "listenPort";

    static final String KEY_DEADLINE_MS = "deadlineMs";

    static final long DEFAULT_DEADLINE_MS = 5_000L;

    static final Set<String> KNOWN_KEYS = new LinkedHashSet<>(List.of(
            KEY_PURPOSE, KEY_PUBLISH_HOST, KEY_PUBLISH_PORT, KEY_PINNED_VERSION, KEY_LISTEN_PORT, KEY_DEADLINE_MS));

    public CrossServerProcessConfig {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(publishHost, "publishHost");
        if (purpose.isBlank()) {
            throw new IllegalArgumentException("purpose 不能为空");
        }
        if (publishHost.isBlank()) {
            throw new IllegalArgumentException("publishHost 不能为空");
        }
        if (publishPort <= 0 || publishPort > 65535) {
            throw new IllegalArgumentException("publishPort 越界（1..65535）：" + publishPort);
        }
        if (pinnedVersion <= 0) {
            throw new IllegalArgumentException("pinnedVersion 必须为正（0 是「由存储分配」的占位值）：" + pinnedVersion);
        }
        if (listenPort < 0 || listenPort > 65535) {
            throw new IllegalArgumentException("listenPort 越界（0..65535，0 = 系统分配）：" + listenPort);
        }
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("deadlineMs 必须为正：" + deadlineMs);
        }
    }

    /**
     * 读配置文件并解析。
     *
     * @param path 配置文件（UTF-8；中文注释按 UTF-8 读）
     * @return 校验通过的配置
     * @throws UncheckedIOException     文件读不了
     * @throws IllegalArgumentException 配置非法（消息里带文件路径与全部问题）
     */
    public static CrossServerProcessConfig load(Path path) {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException("读不了跨服配置 " + path.toAbsolutePath().normalize() + "：" + e, e);
        }
        return parse(properties, path);
    }

    /** 按系统属性读配置；未设置时返回空。 */
    public static Optional<CrossServerProcessConfig> loadConfigured() {
        String path = System.getProperty(CONFIG_PATH_PROPERTY);
        if (path == null || path.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(load(Path.of(path)));
    }

    /**
     * 解析并校验：一次报出<b>全部</b>问题，而不是遇到第一个就抛。
     *
     * @param properties 已读入的配置
     * @param source     配置文件路径（只用于报错定位；不读它）
     * @return 校验通过的配置
     * @throws IllegalArgumentException 有任何缺键或非法值
     */
    public static CrossServerProcessConfig parse(Properties properties, Path source) {
        Objects.requireNonNull(properties, "properties");
        Objects.requireNonNull(source, "source");

        List<String> problems = new ArrayList<>();
        for (String key : properties.stringPropertyNames()) {
            if (!KNOWN_KEYS.contains(key)) {
                problems.add("不认识的键「" + key + "」（拼错了？已知键：" + String.join(" / ", KNOWN_KEYS) + "）");
            }
        }

        String purpose = required(properties, KEY_PURPOSE, problems);
        String publishHost = required(properties, KEY_PUBLISH_HOST, problems);
        Integer publishPort = requiredInt(properties, KEY_PUBLISH_PORT, problems);
        Long pinnedVersion = requiredLong(properties, KEY_PINNED_VERSION, problems);
        Integer listenPort = requiredInt(properties, KEY_LISTEN_PORT, problems);
        Long deadlineMs = optionalLong(properties, KEY_DEADLINE_MS, DEFAULT_DEADLINE_MS, problems);

        if (publishPort != null && (publishPort <= 0 || publishPort > 65535)) {
            problems.add("「" + KEY_PUBLISH_PORT + "」越界（1..65535）：" + publishPort);
        }
        if (pinnedVersion != null && pinnedVersion <= 0) {
            problems.add("「" + KEY_PINNED_VERSION + "」必须为正（0 是「由存储分配」的占位值）：" + pinnedVersion);
        }
        if (listenPort != null && (listenPort < 0 || listenPort > 65535)) {
            problems.add("「" + KEY_LISTEN_PORT + "」越界（0..65535，0 = 系统分配）：" + listenPort);
        }
        if (deadlineMs != null && deadlineMs <= 0) {
            problems.add("「" + KEY_DEADLINE_MS + "」必须为正：" + deadlineMs);
        }

        if (!problems.isEmpty()) {
            StringBuilder text = new StringBuilder("跨服配置有 ").append(problems.size())
                    .append(" 处问题（文件：").append(source.toAbsolutePath().normalize()).append("）：");
            for (String problem : problems) {
                text.append(System.lineSeparator()).append("  - ").append(problem);
            }
            throw new IllegalArgumentException(text.toString());
        }
        return new CrossServerProcessConfig(purpose, publishHost, publishPort, pinnedVersion, listenPort, deadlineMs);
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

    private static Long requiredLong(Properties properties, String key, List<String> problems) {
        String value = required(properties, key, problems);
        return value == null ? null : parseLong(key, value, problems);
    }

    private static Long optionalLong(Properties properties, String key, long fallback, List<String> problems) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return parseLong(key, value.trim(), problems);
    }

    private static Integer parseInt(String key, String value, List<String> problems) {
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException e) {
            problems.add("「" + key + "」=「" + value + "」不是整数");
            return null;
        }
    }

    private static Long parseLong(String key, String value, List<String> problems) {
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException e) {
            problems.add("「" + key + "」=「" + value + "」不是整数");
            return null;
        }
    }
}
