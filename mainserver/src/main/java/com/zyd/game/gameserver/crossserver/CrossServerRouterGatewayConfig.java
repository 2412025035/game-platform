package com.zyd.game.gameserver.crossserver;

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
 * <b>多路跨服网关的配置</b>：控制面地址 + 本进程要用到的那些 purpose。
 *
 * <p><b>与 {@link CrossServerGatewayConfig} 的关系</b>：那一份是「一个用途、一个固定的跨服进程」的旧形态；
 * 这一份只填控制面，具体打到哪台由承载方案决定 —— 扩缩容与切主因此不需要改本进程的配置。
 *
 * <p><b>默认关闭</b>：{@code -Dcom.zyd.game.crossserver.routerConfigPath} 未设置 = 不创建网关
 * （只打一行 INFO）。配置了但不合法则<b>抛</b>：配了说明打算用，折成「跳过」会让上线时才发现跨服不可用。
 *
 * <p><b>并发</b>：不可变记录。
 *
 * @param controlHost        控制面地址（承载查询与节点目录）
 * @param controlPort        控制面端口
 * @param purposes           本进程会用到的用途集合（空集合会被拒绝）
 * @param deadlineMs         单次控制面调用 / 跨服调用的超时
 * @param refreshIntervalMs  路由表刷新间隔
 * @param source             配置文件路径（只用于报错定位）
 */
public record CrossServerRouterGatewayConfig(String controlHost, int controlPort, Set<String> purposes,
                                             long deadlineMs, long refreshIntervalMs, Path source) {

    /** 配置文件路径的系统属性名。 */
    public static final String CONFIG_PATH_PROPERTY = "com.zyd.game.crossserver.routerConfigPath";

    static final String KEY_CONTROL_HOST = "control.host";

    static final String KEY_CONTROL_PORT = "control.port";

    static final String KEY_PURPOSES = "purposes";

    static final String KEY_DEADLINE_MS = "deadlineMs";

    static final String KEY_REFRESH_INTERVAL_MS = "refreshIntervalMs";

    static final Set<String> KNOWN_KEYS = new LinkedHashSet<>(List.of(
            KEY_CONTROL_HOST, KEY_CONTROL_PORT, KEY_PURPOSES, KEY_DEADLINE_MS, KEY_REFRESH_INTERVAL_MS));

    static final long DEFAULT_DEADLINE_MS = 5_000L;

    static final long DEFAULT_REFRESH_INTERVAL_MS = 30_000L;

    public CrossServerRouterGatewayConfig {
        Objects.requireNonNull(controlHost, "controlHost");
        Objects.requireNonNull(purposes, "purposes");
        Objects.requireNonNull(source, "source");
        if (controlHost.isBlank()) {
            throw new IllegalArgumentException("control.host 不能为空");
        }
        if (controlPort <= 0 || controlPort > 65535) {
            throw new IllegalArgumentException("control.port 越界（1..65535）：" + controlPort);
        }
        if (purposes.isEmpty()) {
            throw new IllegalArgumentException("purposes 不能为空：一个用途都没有的网关没有意义");
        }
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("deadlineMs 必须为正：" + deadlineMs);
        }
        if (refreshIntervalMs <= 0) {
            throw new IllegalArgumentException("refreshIntervalMs 必须为正：" + refreshIntervalMs);
        }
        purposes = Set.copyOf(purposes);
    }

    /** 按系统属性读；未配置返回空，配置了但非法则抛。 */
    public static Optional<CrossServerRouterGatewayConfig> loadConfigured() {
        String path = System.getProperty(CONFIG_PATH_PROPERTY);
        if (path == null || path.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(load(Path.of(path)));
    }

    /** 从文件读（未知键报错）。 */
    public static CrossServerRouterGatewayConfig load(Path file) {
        Objects.requireNonNull(file, "file");
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException("读不了多路跨服网关配置 " + file.toAbsolutePath().normalize(), e);
        }
        return parse(properties, file);
    }

    /** 解析并一次报出全部问题。 */
    public static CrossServerRouterGatewayConfig parse(Properties properties, Path source) {
        Objects.requireNonNull(properties, "properties");
        Objects.requireNonNull(source, "source");
        List<String> problems = new ArrayList<>();
        for (String key : properties.stringPropertyNames()) {
            if (!KNOWN_KEYS.contains(key)) {
                problems.add("不认识的键「" + key + "」（拼错了？已知键：" + String.join(" / ", KNOWN_KEYS) + "）");
            }
        }
        String host = required(properties, KEY_CONTROL_HOST, problems);
        Integer port = requiredInt(properties, KEY_CONTROL_PORT, problems);
        String purposesRaw = required(properties, KEY_PURPOSES, problems);
        Long deadlineMs = optionalLong(properties, KEY_DEADLINE_MS, DEFAULT_DEADLINE_MS, problems);
        Long refreshIntervalMs = optionalLong(properties, KEY_REFRESH_INTERVAL_MS, DEFAULT_REFRESH_INTERVAL_MS,
                problems);

        Set<String> purposes = new LinkedHashSet<>();
        if (purposesRaw != null) {
            for (String token : purposesRaw.split(",")) {
                String value = token.trim();
                if (!value.isEmpty()) {
                    purposes.add(value);
                }
            }
            if (purposes.isEmpty()) {
                problems.add("「" + KEY_PURPOSES + "」解析后一个用途都没有");
            }
        }
        if (port != null && (port <= 0 || port > 65535)) {
            problems.add("「" + KEY_CONTROL_PORT + "」越界（1..65535）：" + port);
        }
        if (deadlineMs != null && deadlineMs <= 0) {
            problems.add("「" + KEY_DEADLINE_MS + "」必须为正：" + deadlineMs);
        }
        if (refreshIntervalMs != null && refreshIntervalMs <= 0) {
            problems.add("「" + KEY_REFRESH_INTERVAL_MS + "」必须为正：" + refreshIntervalMs);
        }
        if (!problems.isEmpty()) {
            StringBuilder text = new StringBuilder("多路跨服网关配置有 ").append(problems.size())
                    .append(" 处问题（文件：").append(source.toAbsolutePath().normalize()).append("）：");
            for (String problem : problems) {
                text.append(System.lineSeparator()).append("  - ").append(problem);
            }
            throw new IllegalArgumentException(text.toString());
        }
        return new CrossServerRouterGatewayConfig(host, port, purposes, deadlineMs, refreshIntervalMs, source);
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
}
