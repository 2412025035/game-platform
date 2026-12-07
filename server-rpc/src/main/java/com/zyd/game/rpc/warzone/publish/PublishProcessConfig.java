package com.zyd.game.rpc.warzone.publish;

import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;

/**
 * <b>发布进程的配置</b>：把一份 properties 文件解析成 {@link WarZonePublishRole.Config} 与两个库的连接信息。
 *
 * <p><b>定位</b>：内部实现，只被 {@link WarZonePublishProcess} 使用；单独成类是为了让
 * 「键名 / 默认值 / 校验」可以被用例直接钉住 —— 这些是运维照着写的东西，
 * 出错时的表现（连错库、按错误时区算周期、把告警阈值配成不可能满足）都不会当场报错。
 *
 * <p><b>哪些键必须显式给，为什么</b>：{@code purpose} / {@code zone} / {@code periodDays} /
 * {@code leadTimeMs} / {@code prepareByMs} 决定「发哪个用途、周期从哪一刻起、提前多久发、什么时候必须发完」——
 * 全是业务口径，猜一个默认值的后果是「版本按别人的口径发出去了」，所以不给默认值。
 * {@code url} / {@code user} / {@code password} / {@code directory.url} 同理：连错库比连不上更难查。
 *
 * <p><b>哪些有默认值</b>：{@code tickIntervalMs}（60000，用户 2026-11-04 拍板的部署形态）、
 * {@code grpcPort}（0 = 只跑调度、不对外提供服务）、{@code driver}
 * （{@code com.mysql.cj.jdbc.Driver}）、以及 {@code directory.user} / {@code directory.password} /
 * {@code directory.driver}（默认与发布库相同）。
 *
 * <p><b>为什么不认识的键一律报错</b>：可选键拼错（例如 {@code tickIntervallMs}）会静默落到默认值 ——
 * 60 秒的默认间隔下，配成 5 秒却仍按 60 秒跑，现象是「改了没生效」，而配置里看不出问题。
 * 报错信息会列出全部已知键，改起来是照着抄一行。
 *
 * <p><b>口令</b>：{@code password} 这个<b>键必须存在</b>（漏写与空口令是两件事），但值允许为空字符串
 * （本机/测试库常有空口令）。{@link Database#toString()} 与 {@link #toString()} 都不输出口令。
 *
 * <p><b>并发</b>：不可变记录，可跨线程共享。
 */
public record PublishProcessConfig(WarZonePublishRole.Config role, Database warzone, Database directory,
                                   Placement placement, Path source) {

    /**
     * 承载分片与租约巡检的参数（2026-12-07）。
     *
     * <p><b>默认关闭</b>：{@code placement=false} 时发布进程只跑周期发布，不绑承载服务、不跑巡检 ——
     * 与仓库「能力默认关闭」同一条：升级一次部署不该因为多了一组表就起不来。
     *
     * @param enabled            是否启用承载分片服务与巡检
     * @param leaseTtlMs         租约有效期
     * @param failoverGraceMs    过期后到自动接管之间的宽限期
     * @param watchdogIntervalMs 巡检间隔
     * @param batchSize          单轮最多处理多少个过期分组
     */
    public record Placement(boolean enabled, long leaseTtlMs, long failoverGraceMs, long watchdogIntervalMs,
                            int batchSize) {

        public Placement {
            if (leaseTtlMs <= 0) {
                throw new IllegalArgumentException("leaseTtlMs 必须为正：" + leaseTtlMs);
            }
            if (failoverGraceMs < 0) {
                throw new IllegalArgumentException("failoverGraceMs 不能为负：" + failoverGraceMs);
            }
            if (watchdogIntervalMs <= 0) {
                throw new IllegalArgumentException("watchdogIntervalMs 必须为正：" + watchdogIntervalMs);
            }
            if (batchSize <= 0) {
                throw new IllegalArgumentException("batchSize 必须为正：" + batchSize);
            }
        }
    }

    /** 发布库（含周期规则表与发布记录）。 */
    public static final String KEY_URL = "url";

    /** 资源库（含 {@code ZoneConfig} / {@code ZoneResource}）：与发布库是两个 schema。 */
    public static final String KEY_DIRECTORY_URL = "directory.url";

    static final String KEY_PURPOSE = "purpose";

    static final String KEY_ZONE = "zone";

    static final String KEY_PERIOD_DAYS = "periodDays";

    static final String KEY_LEAD_TIME_MS = "leadTimeMs";

    static final String KEY_PREPARE_BY_MS = "prepareByMs";

    static final String KEY_TICK_INTERVAL_MS = "tickIntervalMs";

    static final String KEY_GRPC_PORT = "grpcPort";

    static final String KEY_USER = "user";

    static final String KEY_PASSWORD = "password";

    static final String KEY_DRIVER = "driver";

    static final String KEY_DIRECTORY_USER = "directory.user";

    static final String KEY_DIRECTORY_PASSWORD = "directory.password";

    static final String KEY_DIRECTORY_DRIVER = "directory.driver";

    static final String DEFAULT_DRIVER = "com.mysql.cj.jdbc.Driver";

    static final long DEFAULT_TICK_INTERVAL_MS = 60_000L;

    static final int DEFAULT_GRPC_PORT = 0;

    static final String KEY_PLACEMENT = "placement";

    static final String KEY_LEASE_TTL_MS = "leaseTtlMs";

    static final String KEY_FAILOVER_GRACE_MS = "failoverGraceMs";

    static final String KEY_WATCHDOG_INTERVAL_MS = "watchdogIntervalMs";

    static final String KEY_FAILOVER_BATCH_SIZE = "failoverBatchSize";

    /** 全部已知键（顺序即文档顺序）：报「不认识的键」时原样列出来。 */
    static final Set<String> KNOWN_KEYS = new LinkedHashSet<>(List.of(
            KEY_PURPOSE, KEY_ZONE, KEY_PERIOD_DAYS, KEY_LEAD_TIME_MS, KEY_PREPARE_BY_MS,
            KEY_TICK_INTERVAL_MS, KEY_GRPC_PORT,
            KEY_URL, KEY_USER, KEY_PASSWORD, KEY_DRIVER,
            KEY_DIRECTORY_URL, KEY_DIRECTORY_USER, KEY_DIRECTORY_PASSWORD, KEY_DIRECTORY_DRIVER,
            KEY_PLACEMENT, KEY_LEASE_TTL_MS, KEY_FAILOVER_GRACE_MS, KEY_WATCHDOG_INTERVAL_MS,
            KEY_FAILOVER_BATCH_SIZE));

    public PublishProcessConfig {
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(warzone, "warzone");
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(placement, "placement");
        Objects.requireNonNull(source, "source");
    }

    /** 承载服务参数；未启用时为空（调用方据此决定要不要装配）。 */
    public java.util.Optional<WarZonePublishRole.PlacementOptions> placementOptions() {
        return placement.enabled()
                ? java.util.Optional.of(new WarZonePublishRole.PlacementOptions(placement.leaseTtlMs(),
                        placement.failoverGraceMs(), placement.watchdogIntervalMs(), placement.batchSize()))
                : java.util.Optional.empty();
    }

    /**
     * 一个库的连接信息。
     *
     * @param label    给人看的名字（「发布库」/「资源库」）：报错与日志里用它，不用 URL 拼猜
     * @param url      JDBC URL
     * @param user     账号
     * @param password 口令（明文；{@link #toString()} 打码）
     * @param driver   驱动类名
     */
    public record Database(String label, String url, String user, String password, String driver) {

        public Database {
            Objects.requireNonNull(label, "label");
            Objects.requireNonNull(url, "url");
            Objects.requireNonNull(user, "user");
            Objects.requireNonNull(password, "password");
            Objects.requireNonNull(driver, "driver");
        }

        /** 口令打成 {@code ***}：本对象会出现在异常消息与启动日志里。 */
        @Override
        public String toString() {
            return "Database[" + label + ", url=" + url + ", user=" + user + ", password=***, driver=" + driver
                    + "]";
        }
    }

    /**
     * 解析并校验配置。
     *
     * <p>一次报出<b>全部</b>问题（缺键、值非法、互相矛盾），而不是遇到第一个就抛：
     * 改一行跑一次、每次只被告知下一个错，是配置类工具最消耗耐心的形态。
     *
     * @param properties 已读入的配置
     * @param source     配置文件路径（只用于报错定位；不读它）
     * @return 校验通过的配置
     * @throws IllegalArgumentException 有任何缺键或非法值；消息里逐条列出，并带上文件路径
     */
    public static PublishProcessConfig parse(Properties properties, Path source) {
        Objects.requireNonNull(properties, "properties");
        Objects.requireNonNull(source, "source");

        List<String> problems = new ArrayList<>();
        for (String key : properties.stringPropertyNames()) {
            if (!KNOWN_KEYS.contains(key)) {
                problems.add("不认识的键「" + key + "」（拼错了？已知键：" + String.join(" / ", KNOWN_KEYS) + "）");
            }
        }

        String purpose = required(properties, KEY_PURPOSE, problems);
        ZoneOffset offset = zoneOffset(properties.getProperty(KEY_ZONE), problems);
        Integer periodDays = requiredInt(properties, KEY_PERIOD_DAYS, problems);
        Long leadTimeMs = requiredLong(properties, KEY_LEAD_TIME_MS, problems);
        Long prepareByMs = requiredLong(properties, KEY_PREPARE_BY_MS, problems);
        Long tickIntervalMs = optionalLong(properties, KEY_TICK_INTERVAL_MS, DEFAULT_TICK_INTERVAL_MS, problems);
        Integer grpcPort = optionalInt(properties, KEY_GRPC_PORT, DEFAULT_GRPC_PORT, problems);

        String url = required(properties, KEY_URL, problems);
        String user = required(properties, KEY_USER, problems);
        // 口令只要求「键存在」：空口令是合法部署，漏写键不是。
        String password = requiredRaw(properties, KEY_PASSWORD, problems);
        String driver = optionalText(properties, KEY_DRIVER, DEFAULT_DRIVER);
        String directoryUrl = required(properties, KEY_DIRECTORY_URL, problems);
        String directoryUser = optionalText(properties, KEY_DIRECTORY_USER, user);
        String directoryPassword = optionalText(properties, KEY_DIRECTORY_PASSWORD, password);
        String directoryDriver = optionalText(properties, KEY_DIRECTORY_DRIVER, driver);
        String placementRaw = optionalText(properties, KEY_PLACEMENT, "false");
        boolean placementEnabled = false;
        if (placementRaw != null && !placementRaw.isBlank()) {
            if (placementRaw.equalsIgnoreCase("true")) {
                placementEnabled = true;
            } else if (!placementRaw.equalsIgnoreCase("false")) {
                problems.add("「" + KEY_PLACEMENT + "」只能是 true / false：" + placementRaw);
            }
        }
        Long leaseTtlMs = optionalLong(properties, KEY_LEASE_TTL_MS, 15_000L, problems);
        Long failoverGraceMs = optionalLong(properties, KEY_FAILOVER_GRACE_MS, 10_000L, problems);
        Long watchdogIntervalMs = optionalLong(properties, KEY_WATCHDOG_INTERVAL_MS, 3_000L, problems);
        Integer failoverBatchSize = optionalInt(properties, KEY_FAILOVER_BATCH_SIZE, 64, problems);

        if (leaseTtlMs != null && leaseTtlMs <= 0) {
            problems.add("「" + KEY_LEASE_TTL_MS + "」必须为正：" + leaseTtlMs);
        }
        if (failoverGraceMs != null && failoverGraceMs < 0) {
            problems.add("「" + KEY_FAILOVER_GRACE_MS + "」不能为负：" + failoverGraceMs);
        }
        if (watchdogIntervalMs != null && watchdogIntervalMs <= 0) {
            problems.add("「" + KEY_WATCHDOG_INTERVAL_MS + "」必须为正：" + watchdogIntervalMs);
        }
        if (failoverBatchSize != null && failoverBatchSize <= 0) {
            problems.add("「" + KEY_FAILOVER_BATCH_SIZE + "」必须为正：" + failoverBatchSize);
        }

        if (periodDays != null && periodDays <= 0) {
            problems.add("「" + KEY_PERIOD_DAYS + "」必须为正：" + periodDays);
        }
        if (tickIntervalMs != null && tickIntervalMs <= 0) {
            problems.add("「" + KEY_TICK_INTERVAL_MS + "」必须为正：" + tickIntervalMs);
        }
        if (grpcPort != null && (grpcPort < 0 || grpcPort > 65535)) {
            problems.add("「" + KEY_GRPC_PORT + "」越界（0..65535，0 = 不对外提供服务）：" + grpcPort);
        }
        if (leadTimeMs != null && leadTimeMs <= 0) {
            problems.add("「" + KEY_LEAD_TIME_MS + "」必须为正：" + leadTimeMs);
        }
        if (prepareByMs != null && prepareByMs < 0) {
            problems.add("「" + KEY_PREPARE_BY_MS + "」不能为负：" + prepareByMs);
        }
        if (leadTimeMs != null && prepareByMs != null && prepareByMs >= leadTimeMs) {
            problems.add("「" + KEY_PREPARE_BY_MS + "」（" + prepareByMs + "）必须小于「" + KEY_LEAD_TIME_MS
                    + "」（" + leadTimeMs + "）：否则允许发布的时间窗为空，每一期都会在截止之后才被允许发布");
        }

        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(render(source, problems));
        }

        WarZonePublishRole.Config role = new WarZonePublishRole.Config(purpose, offset, periodDays, leadTimeMs,
                prepareByMs, tickIntervalMs, grpcPort);
        return new PublishProcessConfig(role,
                new Database("发布库", url, user, password, driver),
                new Database("资源库", directoryUrl, directoryUser, directoryPassword, directoryDriver),
                new Placement(placementEnabled, leaseTtlMs, failoverGraceMs, watchdogIntervalMs, failoverBatchSize),
                source);
    }

    /** 不输出口令：本对象会出现在启动日志与异常消息里。 */
    @Override
    public String toString() {
        return "PublishProcessConfig[role=" + role + ", warzone=" + warzone + ", directory=" + directory
                + ", placement=" + placement + ", source=" + source + "]";
    }

    // ------------------------------------------------------------------ 解析细节

    private static String render(Path source, List<String> problems) {
        StringBuilder text = new StringBuilder("配置有 ").append(problems.size())
                .append(" 处问题（文件：").append(source.toAbsolutePath().normalize()).append("）：");
        for (String problem : problems) {
            text.append(System.lineSeparator()).append("  - ").append(problem);
        }
        return text.toString();
    }

    private static String required(Properties properties, String key, List<String> problems) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            problems.add("缺少必填键「" + key + "」");
            return null;
        }
        return value.trim();
    }

    /** 只要求「键在」（值可以为空）。 */
    private static String requiredRaw(Properties properties, String key, List<String> problems) {
        String value = properties.getProperty(key);
        if (value == null) {
            problems.add("缺少必填键「" + key + "」（口令为空也要写这一行：漏写与空口令是两件事）");
            return null;
        }
        return value;
    }

    private static String optionalText(Properties properties, String key, String fallback) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return value.trim();
    }

    private static Integer requiredInt(Properties properties, String key, List<String> problems) {
        String value = required(properties, key, problems);
        return value == null ? null : parseInteger(key, value, problems);
    }

    private static Integer optionalInt(Properties properties, String key, int fallback, List<String> problems) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return parseInteger(key, value.trim(), problems);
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

    private static Integer parseInteger(String key, String value, List<String> problems) {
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
            problems.add("「" + key + "」=「" + value + "」不是整数（毫秒数，例如一天是 86400000）");
            return null;
        }
    }

    /**
     * 解析周期对齐时区。
     *
     * <p>只接受固定偏移（{@code UTC} / {@code Z} / {@code +08:00} / {@code -05:30}），
     * 不接受 {@code Asia/Shanghai} 这类地区时区：周期边界必须与「有没有夏令时」无关，
     * 否则一年里有两天周期长度不是 24 小时，而周期键、摘要、发布记录都会跟着变。
     * 中国大陆没有夏令时，{@code +08:00} 与它等价。
     */
    private static ZoneOffset zoneOffset(String text, List<String> problems) {
        if (text == null || text.isBlank()) {
            problems.add("缺少必填键「" + KEY_ZONE + "」（周期边界由它决定：UTC / +08:00 / -05:30）");
            return null;
        }
        String trimmed = text.trim();
        try {
            if ("UTC".equalsIgnoreCase(trimmed) || "Z".equalsIgnoreCase(trimmed)) {
                return ZoneOffset.UTC;
            }
            return ZoneOffset.of(trimmed);
        } catch (DateTimeException e) {
            problems.add("「" + KEY_ZONE + "」=「" + trimmed + "」不是合法偏移：接受 UTC / Z / +08:00 / -05:30"
                    + "（不接受地区时区：周期边界不能随夏令时变化）");
            return null;
        }
    }
}
