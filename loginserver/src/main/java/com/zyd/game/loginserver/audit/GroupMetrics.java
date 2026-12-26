package com.zyd.game.loginserver.audit;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 按 {@code canaryGroup} 聚合的内存指标（S1 §3.1 / §3.2）。
 *
 * <h2>为什么是进程内滚动窗口</h2>
 * 审计日志是文本，无法直接算「每个灰度组的失败率」；这里把既有审计事件同步做成固定窗口计数，
 * 供 {@code GET /internal/metrics/groups} 暴露给 GM 看板。纯内存、无外部依赖、重启清零；
 * 样本量小的时候看板必须同时展示绝对计数（见设计 §6）。
 *
 * <h2>窗口语义</h2>
 * {@code bucketCount} 个长度为 {@code bucketMillis} 的桶组成一个滚动窗口（默认 5 个 1 分钟桶 = 5 分钟）。
 * 写入按 {@link Clock#millis()} 落到当前桶；读取汇总仍在窗口内的桶，过期桶惰性重置。
 */
public final class GroupMetrics {

    public static final String DEFAULT_GROUP = "default";

    /** 默认窗口：5 个 1 分钟桶，共 5 分钟。 */
    public static final int DEFAULT_BUCKET_COUNT = 5;
    public static final long DEFAULT_BUCKET_MILLIS = 60_000L;

    /** 客户端计数器白名单（与 client/src/hotupdate/metrics.ts 的 METRIC_NAMES 一致）。 */
    public static final Set<String> ALLOWED_CLIENT_COUNTERS = Set.of(
            "h5_update_shell_updated",
            "h5_update_app_updated",
            "h5_update_failures",
            "h5_update_deferred",
            "h5_update_rollbacks",
            "h5_update_unchanged");

    /** 单桶内不同 (canaryGroup, assetGroup, shellBuildId) 的最多保留数，防止恶意载荷撑爆内存。 */
    private static final int MAX_CLIENT_KEYS_PER_BUCKET = 256;

    private static final int MAX_NAME_LENGTH = 32;
    private static final int MAX_BUILD_ID_LENGTH = 64;
    private static final int MAX_REASON_LENGTH = 64;
    private static final int MAX_APP_BUILD_ENTRIES = 16;

    private final Clock clock;
    private final long bucketMillis;
    private final int bucketCount;
    private final ReentrantLock lock = new ReentrantLock();
    private final Bucket[] buckets;

    public GroupMetrics() {
        this(Clock.systemUTC(), DEFAULT_BUCKET_MILLIS, DEFAULT_BUCKET_COUNT);
    }

    public GroupMetrics(Clock clock, long bucketMillis, int bucketCount) {
        if (clock == null) {
            throw new IllegalArgumentException("clock 不能为 null");
        }
        if (bucketMillis <= 0) {
            throw new IllegalArgumentException("bucketMillis 必须为正数：" + bucketMillis);
        }
        if (bucketCount <= 0) {
            throw new IllegalArgumentException("bucketCount 必须为正数：" + bucketCount);
        }
        this.clock = clock;
        this.bucketMillis = bucketMillis;
        this.bucketCount = bucketCount;
        this.buckets = new Bucket[bucketCount];
        for (int i = 0; i < bucketCount; i++) {
            this.buckets[i] = new Bucket();
        }
    }

    // ---------------------------------------------------------------- 登录侧（§3.1）

    /** {@code /zones} 成功（总数 +1）。 */
    public void recordZoneListOk(String group) {
        String g = normalizeName(group);
        withCurrentBucket(bucket -> bucket.loginOf(g).zoneListTotal++);
    }

    /** {@code /zones} 失败（总数与失败数各 +1）。 */
    public void recordZoneListFailed(String group) {
        String g = normalizeName(group);
        withCurrentBucket(bucket -> {
            LoginCell cell = bucket.loginOf(g);
            cell.zoneListTotal++;
            cell.zoneListFailed++;
        });
    }

    /** {@code /choose} 成功。 */
    public void recordChooseOk(String group) {
        String g = normalizeName(group);
        withCurrentBucket(bucket -> {
            LoginCell cell = bucket.loginOf(g);
            cell.chooseTotal++;
            cell.chooseOk++;
        });
    }

    /** {@code /choose} 被业务拒绝（带稳定 reason，如 ZONE_CANARY_HIDDEN）。 */
    public void recordChooseRejected(String group, String reason) {
        String g = normalizeName(group);
        String r = normalizeReason(reason);
        withCurrentBucket(bucket -> {
            LoginCell cell = bucket.loginOf(g);
            cell.chooseTotal++;
            cell.chooseRejected++;
            cell.rejectedReasons.merge(r, 1L, Long::sum);
        });
    }

    /** {@code /choose} 处理失败（带 reason，如 session_store_failed）。 */
    public void recordChooseFailed(String group, String reason) {
        String g = normalizeName(group);
        String r = normalizeReason(reason);
        withCurrentBucket(bucket -> {
            LoginCell cell = bucket.loginOf(g);
            cell.chooseTotal++;
            cell.chooseFailed++;
            cell.failedReasons.merge(r, 1L, Long::sum);
        });
    }

    // ---------------------------------------------------------------- 客户端上报（§3.2）

    /**
     * 记录一次客户端指标上报：按 {@code (canaryGroup, assetGroup, shellBuildId)} 聚合。
     *
     * <p>只接受白名单内的计数器名与非负数值；非法条目静默丢弃（入口控制器已做过 400 校验，这里是第二道防线）。
     */
    public void recordClientReport(String canaryGroup, String assetGroup, String shellBuildId,
                                   Map<String, Long> counters, Map<String, String> appBuildIds,
                                   String scenario) {
        String canary = normalizeName(canaryGroup);
        String asset = normalizeName(assetGroup);
        String shell = truncate(shellBuildId == null ? "" : shellBuildId.trim(), MAX_BUILD_ID_LENGTH);
        String scenarioName = normalizeScenario(scenario);
        ClientKey key = new ClientKey(canary, asset, shell);
        withCurrentBucket(bucket -> {
            ClientCell cell = bucket.clients.get(key);
            if (cell == null) {
                if (bucket.clients.size() >= MAX_CLIENT_KEYS_PER_BUCKET) {
                    return;
                }
                cell = new ClientCell();
                bucket.clients.put(key, cell);
            }
            cell.reports++;
            if (counters != null) {
                for (Map.Entry<String, Long> entry : counters.entrySet()) {
                    String name = entry.getKey();
                    Long value = entry.getValue();
                    if (name == null || value == null || value < 0L || !ALLOWED_CLIENT_COUNTERS.contains(name)) {
                        continue;
                    }
                    cell.counters.merge(name, value, Long::sum);
                }
            }
            if (appBuildIds != null) {
                int added = cell.appBuildIds.size();
                for (Map.Entry<String, String> entry : appBuildIds.entrySet()) {
                    String appId = entry.getKey();
                    String buildId = entry.getValue();
                    if (appId == null || buildId == null) {
                        continue;
                    }
                    String normalizedApp = normalizeName(appId);
                    String normalizedBuild = truncate(buildId.trim(), MAX_BUILD_ID_LENGTH);
                    if (!cell.appBuildIds.containsKey(normalizedApp) && added >= MAX_APP_BUILD_ENTRIES) {
                        continue;
                    }
                    if (!cell.appBuildIds.containsKey(normalizedApp)) {
                        added++;
                    }
                    cell.appBuildIds.put(normalizedApp, normalizedBuild);
                }
            }
            cell.scenarios.merge(scenarioName, 1L, Long::sum);
        });
    }

    // ---------------------------------------------------------------- 快照

    /** 当前窗口内的汇总快照（只读拷贝）。 */
    public Snapshot snapshot() {
        long nowMs = clock.millis();
        long currentEpoch = Math.floorDiv(nowMs, bucketMillis);
        long oldestEpoch = currentEpoch - bucketCount + 1;
        List<Bucket> active = new ArrayList<>();
        lock.lock();
        try {
            for (Bucket bucket : buckets) {
                if (bucket.epoch >= oldestEpoch && bucket.epoch <= currentEpoch) {
                    active.add(bucket);
                }
            }
            // 按时间升序汇总：appBuildIds 以较新桶为准（旧的先写、新的覆盖）。
            active.sort(Comparator.comparingLong(bucket -> bucket.epoch));
            Map<String, LoginAccumulator> login = new TreeMap<>();
            Map<ClientKey, ClientAccumulator> clients = new TreeMap<>();
            for (Bucket bucket : active) {
                for (Map.Entry<String, LoginCell> entry : bucket.login.entrySet()) {
                    LoginAccumulator acc = login.computeIfAbsent(entry.getKey(), ignored -> new LoginAccumulator());
                    acc.add(entry.getValue());
                }
                for (Map.Entry<ClientKey, ClientCell> entry : bucket.clients.entrySet()) {
                    ClientAccumulator acc = clients.computeIfAbsent(entry.getKey(), ignored -> new ClientAccumulator());
                    acc.add(entry.getValue());
                }
            }
            List<LoginGroupMetrics> loginGroups = new ArrayList<>();
            for (Map.Entry<String, LoginAccumulator> entry : login.entrySet()) {
                loginGroups.add(entry.getValue().toRecord(entry.getKey()));
            }
            List<ClientGroupMetrics> clientMetrics = new ArrayList<>();
            for (Map.Entry<ClientKey, ClientAccumulator> entry : clients.entrySet()) {
                ClientKey key = entry.getKey();
                clientMetrics.add(entry.getValue().toRecord(key.canaryGroup(), key.assetGroup(), key.shellBuildId()));
            }
            return new Snapshot(nowMs, (int) ((bucketMillis * bucketCount) / 1000L),
                    oldestEpoch * bucketMillis, List.copyOf(loginGroups), List.copyOf(clientMetrics));
        } finally {
            lock.unlock();
        }
    }

    private void withCurrentBucket(java.util.function.Consumer<Bucket> action) {
        long epoch = Math.floorDiv(clock.millis(), bucketMillis);
        int index = (int) Math.floorMod(epoch, (long) bucketCount);
        lock.lock();
        try {
            Bucket bucket = buckets[index];
            if (bucket.epoch != epoch) {
                bucket.reset(epoch);
            }
            action.accept(bucket);
        } finally {
            lock.unlock();
        }
    }

    private static String normalizeName(String value) {
        if (value == null) {
            return DEFAULT_GROUP;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_NAME_LENGTH || !trimmed.matches("[A-Za-z0-9_.-]+")) {
            return DEFAULT_GROUP;
        }
        return trimmed;
    }

    private static String normalizeReason(String reason) {
        if (reason == null) {
            return "unknown";
        }
        String trimmed = reason.trim();
        if (trimmed.isEmpty()) {
            return "unknown";
        }
        return truncate(trimmed, MAX_REASON_LENGTH);
    }

    private static String normalizeScenario(String scenario) {
        if (scenario == null) {
            return "unknown";
        }
        String trimmed = scenario.trim();
        if (trimmed.isEmpty() || trimmed.length() > MAX_NAME_LENGTH || !trimmed.matches("[A-Za-z0-9_.:-]+")) {
            return "unknown";
        }
        return trimmed;
    }

    private static String truncate(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    private static double rate(long numerator, long denominator) {
        return denominator <= 0L ? 0.0 : (double) numerator / (double) denominator;
    }

    // ---------------------------------------------------------------- 内部结构

    private static final class Bucket {
        private long epoch = Long.MIN_VALUE;
        private final Map<String, LoginCell> login = new HashMap<>();
        private final Map<ClientKey, ClientCell> clients = new HashMap<>();

        private void reset(long newEpoch) {
            epoch = newEpoch;
            login.clear();
            clients.clear();
        }

        private LoginCell loginOf(String group) {
            return login.computeIfAbsent(group, ignored -> new LoginCell());
        }
    }

    private static final class LoginCell {
        private long zoneListTotal;
        private long zoneListFailed;
        private long chooseTotal;
        private long chooseOk;
        private long chooseRejected;
        private long chooseFailed;
        private final Map<String, Long> rejectedReasons = new HashMap<>();
        private final Map<String, Long> failedReasons = new HashMap<>();
    }

    private static final class LoginAccumulator {
        private long zoneListTotal;
        private long zoneListFailed;
        private long chooseTotal;
        private long chooseOk;
        private long chooseRejected;
        private long chooseFailed;
        private final Map<String, Long> rejectedReasons = new TreeMap<>();
        private final Map<String, Long> failedReasons = new TreeMap<>();

        private void add(LoginCell cell) {
            zoneListTotal += cell.zoneListTotal;
            zoneListFailed += cell.zoneListFailed;
            chooseTotal += cell.chooseTotal;
            chooseOk += cell.chooseOk;
            chooseRejected += cell.chooseRejected;
            chooseFailed += cell.chooseFailed;
            cell.rejectedReasons.forEach((reason, count) -> rejectedReasons.merge(reason, count, Long::sum));
            cell.failedReasons.forEach((reason, count) -> failedReasons.merge(reason, count, Long::sum));
        }

        private LoginGroupMetrics toRecord(String group) {
            return new LoginGroupMetrics(group, zoneListTotal, zoneListFailed, chooseTotal, chooseOk,
                    chooseRejected, chooseFailed,
                    rate(zoneListFailed, zoneListTotal),
                    rate(chooseRejected + chooseFailed, chooseTotal),
                    java.util.Collections.unmodifiableMap(new TreeMap<>(rejectedReasons)),
                    java.util.Collections.unmodifiableMap(new TreeMap<>(failedReasons)));
        }
    }

    private record ClientKey(String canaryGroup, String assetGroup, String shellBuildId)
            implements Comparable<ClientKey> {

        @Override
        public int compareTo(ClientKey other) {
            int byCanary = canaryGroup.compareTo(other.canaryGroup);
            if (byCanary != 0) {
                return byCanary;
            }
            int byAsset = assetGroup.compareTo(other.assetGroup);
            if (byAsset != 0) {
                return byAsset;
            }
            return shellBuildId.compareTo(other.shellBuildId);
        }
    }

    private static final class ClientCell {
        private long reports;
        private final Map<String, Long> counters = new HashMap<>();
        private final Map<String, Long> scenarios = new HashMap<>();
        private final Map<String, String> appBuildIds = new LinkedHashMap<>();
    }

    private static final class ClientAccumulator {
        private long reports;
        private final Map<String, Long> counters = new TreeMap<>();
        private final Map<String, Long> scenarios = new TreeMap<>();
        private final Map<String, String> appBuildIds = new LinkedHashMap<>();

        private void add(ClientCell cell) {
            reports += cell.reports;
            cell.counters.forEach((name, value) -> counters.merge(name, value, Long::sum));
            cell.scenarios.forEach((name, value) -> scenarios.merge(name, value, Long::sum));
            appBuildIds.putAll(cell.appBuildIds);
        }

        private ClientGroupMetrics toRecord(String canaryGroup, String assetGroup, String shellBuildId) {
            return new ClientGroupMetrics(canaryGroup, assetGroup, shellBuildId, reports,
                    java.util.Collections.unmodifiableMap(new TreeMap<>(counters)),
                    java.util.Collections.unmodifiableMap(new TreeMap<>(scenarios)),
                    java.util.Collections.unmodifiableMap(new LinkedHashMap<>(appBuildIds)));
        }
    }

    // ---------------------------------------------------------------- 对外模型

    /**
     * 一个账号灰度组在当前窗口内的登录指标。
     *
     * @param canaryGroup        灰度组
     * @param zoneListTotal      区服列表请求总数（成功 + 失败）
     * @param zoneListFailed     区服列表失败数
     * @param chooseTotal        选服请求总数（成功 + 拒绝 + 失败）
     * @param chooseOk           选服成功数
     * @param chooseRejected     选服业务拒绝数
     * @param chooseFailed       选服处理失败数
     * @param zoneListFailureRate 区服列表失败率（分母为 0 时为 0）
     * @param chooseFailureRate  选服失败率 =（拒绝 + 失败）/ 总数（分母为 0 时为 0）
     * @param rejectedReasons    拒绝原因分布
     * @param failedReasons      失败原因分布
     */
    public record LoginGroupMetrics(String canaryGroup, long zoneListTotal, long zoneListFailed,
                                    long chooseTotal, long chooseOk, long chooseRejected, long chooseFailed,
                                    double zoneListFailureRate, double chooseFailureRate,
                                    Map<String, Long> rejectedReasons, Map<String, Long> failedReasons) {
    }

    /**
     * 一个 (canaryGroup, assetGroup, shellBuildId) 的客户端上报汇总。
     *
     * @param appBuildIds 最近一次上报里各 app 的 buildId（按 appId 索引）
     */
    public record ClientGroupMetrics(String canaryGroup, String assetGroup, String shellBuildId,
                                     long reports, Map<String, Long> counters, Map<String, Long> scenarios,
                                     Map<String, String> appBuildIds) {
    }

    /**
     * 当前窗口快照。
     *
     * @param generatedAtMs 生成时刻
     * @param windowSeconds 窗口长度（秒）
     * @param windowStartMs 窗口起点
     */
    public record Snapshot(long generatedAtMs, int windowSeconds, long windowStartMs,
                           List<LoginGroupMetrics> loginGroups, List<ClientGroupMetrics> clientMetrics) {
    }
}
