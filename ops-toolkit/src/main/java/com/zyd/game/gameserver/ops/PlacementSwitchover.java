package com.zyd.game.gameserver.ops;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Optional;
import java.util.Properties;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.warzone.lease.FilePlacementAuditLog;
import com.zyd.game.misc.warzone.lease.JdbcPlacementLeaseStore;
import com.zyd.game.misc.warzone.lease.PlacementControlService;
import com.zyd.game.misc.warzone.lease.PlacementLeaseException;
import com.zyd.game.misc.warzone.lease.UnitLease;
import com.zyd.game.misc.warzone.lease.UnitLeaseState;
import com.zyd.game.misc.warzone.lease.UnitRouteSpec;

/**
 * <b>合服单元手工切主（M1 控制面 CLI / 紧急回退入口）</b>：把 {@code game_unit_lease} 从
 * {@code ACTIVE} 推到 {@code DRAINING}，等旧主上报 {@code FLUSHED}，再把 owner 切给目标节点
 * 并把 epoch +1。
 *
 * <h2>协议（Stop-Flush-Fence-Load）</h2>
 * <ol>
 *   <li>控制面（本工具）：{@code ACTIVE → DRAINING}（条件 {@code OwnerEpoch=expected}）；</li>
 *   <li>旧主（游戏服）：看到 DRAINING → 踢人/等走完/刷库 → 条件更新 {@code DRAINING → FLUSHED}；</li>
 *   <li>控制面：看到 FLUSHED → {@code OwnerNodeId=target, OwnerEpoch+1, ACTIVE}
 *       （条件 {@code OwnerEpoch=expected AND State='FLUSHED'}）；</li>
 *   <li>新主：看到 ACTIVE 且 owner=自己 → 立即重载区服。</li>
 * </ol>
 *
 * <p><b>M1 收敛</b>：四类 SQL 已抽到 {@link JdbcPlacementLeaseStore}（控制面服务与 CLI 共用），
 * 本工具不再自己拼 SQL；默认强制要求 {@code --reason}，每次迁移写审计流水（含 operator/source=cli）。
 * {@code --force} 保留为紧急回退入口（跳过 FLUSHED，直接推进 epoch 与 owner）；
 * {@code --rollback} 在 FLUSHED 状态下把 owner 指回 {@code --target} 并 epoch+1。
 *
 * <h2>用法</h2>
 * <pre>{@code
 * java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
 *      -cp "ops-toolkit/target/classes;ops-toolkit/target/cp.txt;<驱动 jar>" \
 *      com.zyd.game.gameserver.ops.PlacementSwitchover \
 *      --credentials=C:/secure/resource-db.properties \
 *      --unit=70 --target=2 --reason="例行迁服" [--epoch=5] [--timeout-ms=60000] [--poll-ms=1000] \
 *      [--operator=alice] [--audit-file=placement-audit.jsonl] [--dry-run] [--force] [--rollback]
 * }</pre>
 *
 * <p><b>凭据</b>：{@code --credentials} 缺省取 {@link OpsEnv#dbProperties()}；文件键
 * {@code url} / {@code user} / {@code password} / 可选 {@code driver}。口令只从仓库外读。
 *
 * <p><b>并发</b>：单次进程；数据库条件更新保证并发切主只有一个成功。
 */
public final class PlacementSwitchover {

    private PlacementSwitchover() {
    }

    public static void main(String[] args) {
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            printUsage();
            System.exit(2);
            return;
        }
        if (options.help) {
            printUsage();
            return;
        }
        try {
            run(options);
        } catch (IllegalArgumentException e) {
            System.err.println("参数/配置错误：" + e.getMessage());
            System.exit(2);
        } catch (PlacementLeaseException e) {
            System.err.println("切主失败：" + e.getMessage());
            System.exit(3);
        } catch (IllegalStateException e) {
            System.err.println("切主失败：" + e.getMessage());
            System.exit(3);
        } catch (Exception e) {
            System.err.println("切主异常：" + e);
            e.printStackTrace();
            System.exit(4);
        }
    }

    private static void run(Options options) throws Exception {
        Path credentialsPath = options.credentials != null ? options.credentials : OpsEnv.dbProperties();
        if (credentialsPath == null) {
            throw new IllegalArgumentException("没有凭据文件：加 --credentials=<properties>，"
                    + "或在 ops.properties 里配 dbProperties");
        }
        Properties credentials = loadCredentials(credentialsPath);
        String url = require(credentials, "url", credentialsPath);
        String user = require(credentials, "user", credentialsPath);
        String password = credentials.getProperty("password", "");
        String driver = credentials.getProperty("driver", "").trim();
        if (!driver.isEmpty()) {
            Class.forName(driver);
        }
        Jdbc jdbc = new Jdbc(new DriverManagerDataSource(url, user, password));
        PlacementControlService service = new PlacementControlService(new JdbcPlacementLeaseStore(
                new com.zyd.game.jdbc.JdbcTransactionRunner(jdbc),
                System::currentTimeMillis, new FilePlacementAuditLog(options.auditFile), "cli",
                JdbcPlacementLeaseStore.DEFAULT_ROUTE_TTL_MS));
        UnitRouteSpec routeSpec = new UnitRouteSpec(options.releaseGroup, options.minClientAsset,
                options.minClientVersion);

        UnitLease current;
        try {
            current = service.get(options.unitId);
        } catch (PlacementLeaseException e) {
            if (e.code() == PlacementLeaseException.Code.NOT_FOUND) {
                throw new IllegalArgumentException("game_unit_lease 里没有 ZoneUnitId=" + options.unitId
                        + " 的行：先接入租约表（06-resource.schema.sql）并由控制面导入静态归属");
            }
            throw e;
        }
        long expectedEpoch = options.epoch >= 0 ? options.epoch : current.ownerEpoch();
        System.out.println("SWITCHOVER_CURRENT unit=" + options.unitId + " owner=" + current.ownerNodeId()
                + " epoch=" + current.ownerEpoch() + " state=" + current.state()
                + " expectedEpoch=" + expectedEpoch + " target=" + options.targetNodeId
                + " operator=" + options.operator);
        if (current.ownerNodeId() == options.targetNodeId && current.state() == UnitLeaseState.ACTIVE
                && current.ownerEpoch() == expectedEpoch + 1) {
            System.out.println("SWITCHOVER_ALREADY_DONE：目标节点已经是 owner（epoch=" + current.ownerEpoch() + "）");
            return;
        }

        if (options.rollback) {
            if (options.dryRun) {
                System.out.println("SWITCHOVER_DRY_RUN rollback：FLUSHED 状态下指回 owner="
                        + options.targetNodeId + " epoch=" + (expectedEpoch + 1));
                return;
            }
            service.rollback(options.unitId, options.targetNodeId, expectedEpoch, routeSpec,
                    options.reason, options.operator);
            System.out.println("SWITCHOVER_ROLLED_BACK unit=" + options.unitId + " owner="
                    + options.targetNodeId + " epoch=" + (expectedEpoch + 1));
            return;
        }

        if (options.force) {
            if (options.dryRun) {
                System.out.println("SWITCHOVER_DRY_RUN force：跳过 DRAINING/FLUSHED，直接 owner="
                        + options.targetNodeId + " epoch=" + (expectedEpoch + 1));
                return;
            }
            service.forceHandoff(options.unitId, options.targetNodeId, expectedEpoch, routeSpec,
                    options.reason, options.operator, true);
            System.out.println("SWITCHOVER_FORCED owner=" + options.targetNodeId
                    + " epoch=" + (expectedEpoch + 1) + "（跳过了 FLUSHED；未刷数据可能丢失）");
            return;
        }

        if (current.state() != UnitLeaseState.DRAINING && current.state() != UnitLeaseState.FLUSHED) {
            if (current.state() == UnitLeaseState.FENCED) {
                throw new IllegalStateException("单元已 FENCED（旧主失权）：不能按正常切主完成；"
                        + "确认数据后改用 --force");
            }
            if (options.dryRun) {
                System.out.println("SWITCHOVER_DRY_RUN 正常切主：ACTIVE → DRAINING → 等 FLUSHED → owner="
                        + options.targetNodeId + " epoch=" + (expectedEpoch + 1));
                return;
            }
            service.beginDrain(options.unitId, expectedEpoch, options.reason, options.operator);
            System.out.println("SWITCHOVER_DRAINING unit=" + options.unitId + " epoch=" + expectedEpoch);
        } else if (options.dryRun) {
            System.out.println("SWITCHOVER_DRY_RUN 当前已是 " + current.state() + "：只等 FLUSHED 后切 owner="
                    + options.targetNodeId + " epoch=" + (expectedEpoch + 1));
            return;
        }

        long deadline = System.currentTimeMillis() + options.timeoutMs;
        while (true) {
            UnitLease lease = service.get(options.unitId);
            if (lease.state() == UnitLeaseState.FLUSHED) {
                System.out.println("SWITCHOVER_FLUSHED unit=" + options.unitId
                        + " epoch=" + lease.ownerEpoch());
                break;
            }
            if (lease.state() == UnitLeaseState.FENCED) {
                throw new IllegalStateException("单元已 FENCED（旧主失权）：不能按正常切主完成；"
                        + "确认数据后改用 --force");
            }
            if (lease.ownerEpoch() != expectedEpoch) {
                throw new IllegalStateException("轮询期间 epoch 变了：expected=" + expectedEpoch
                        + " actual=" + lease.ownerEpoch() + "（有人先切了）");
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new IllegalStateException("等待 FLUSHED 超时（" + options.timeoutMs + "ms）："
                        + "旧主可能用户没走完/刷库失败。看旧主日志的 <Drain> 行；确认可丢未刷数据后用 --force");
            }
            Thread.sleep(options.pollMs);
        }

        try {
            service.completeHandoff(options.unitId, options.targetNodeId, expectedEpoch, routeSpec,
                    options.reason, options.operator);
        } catch (PlacementLeaseException e) {
            Optional<UnitLease> latest = Optional.empty();
            try {
                latest = Optional.of(service.get(options.unitId));
            } catch (PlacementLeaseException ignored) {
                // 保持原错误
            }
            if (latest.isPresent() && latest.get().ownerNodeId() == options.targetNodeId
                    && latest.get().ownerEpoch() == expectedEpoch + 1
                    && latest.get().state() == UnitLeaseState.ACTIVE) {
                System.out.println("SWITCHOVER_ALREADY_DONE：目标节点已经是 owner（epoch="
                        + latest.get().ownerEpoch() + "）");
                return;
            }
            throw e;
        }
        System.out.println("SWITCHOVER_DONE unit=" + options.unitId + " owner=" + options.targetNodeId
                + " epoch=" + (expectedEpoch + 1) + "（新主会在 2 秒内看到 ACTIVE 并重载区服）");
    }

    private static Properties loadCredentials(Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        if (!Files.isRegularFile(normalized)) {
            throw new IllegalArgumentException("找不到凭据文件：" + normalized);
        }
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(normalized, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException("读不了凭据文件：" + normalized, e);
        }
        return properties;
    }

    private static String require(Properties properties, String key, Path source) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("凭据文件缺少键「" + key + "」：" + source
                    + "（需要 url / user / password）");
        }
        return value.trim();
    }

    private static void printUsage() {
        System.err.println("用法：PlacementSwitchover [--credentials=<properties>] --unit=<id> --target=<nodeId>"
                + " --reason=<原因>");
        System.err.println("                        --release-group=<组> --min-client-asset=<build>"
                + " [--min-client-version=<semver>]");
        System.err.println("                        [--epoch=<expected>] [--timeout-ms=60000] [--poll-ms=1000]");
        System.err.println("                        [--operator=<name>] [--audit-file=<jsonl>]");
        System.err.println("                        [--dry-run] [--force] [--rollback]");
        System.err.println("  --unit              合服单元 id（game_unit_lease.ZoneUnitId）");
        System.err.println("  --target            目标节点 id（nodeconfig.NodeId；其 PeerHostPort 写入路由）");
        System.err.println("  --release-group     目标进程组（发布组）名（必填）");
        System.err.println("  --min-client-asset  最低客户端外壳 build（必填，按 buildId 字典序比较）");
        System.err.println("  --min-client-version 最低客户端版本（空 = 不限制版本）");
        System.err.println("  --reason            操作原因（写审计；非 dry-run 必填）");
        System.err.println("  --operator          操作者（默认当前系统用户；写审计）");
        System.err.println("  --audit-file        审计流水文件（默认 placement-audit.jsonl）");
        System.err.println("  --epoch             期望代次；不写则读当前行");
        System.err.println("  --force             紧急回退：跳过 DRAINING/FLUSHED 等待，直接推进 epoch 与 owner");
        System.err.println("  --rollback          FLUSHED 状态下把 owner 指回 --target（epoch+1）");
        System.err.println("  --dry-run           只打印计划，不写库");
    }

    /** 参数（包内可见：用例只测解析，不连库）。 */
    static final class Options {

        final int unitId;

        final int targetNodeId;

        final long epoch;

        final long timeoutMs;

        final long pollMs;

        final boolean force;

        final boolean rollback;

        final boolean dryRun;

        final boolean help;

        final Path credentials;

        final String reason;

        final String operator;

        final Path auditFile;

        final String releaseGroup;

        final String minClientAsset;

        final String minClientVersion;

        private Options(int unitId, int targetNodeId, long epoch, long timeoutMs, long pollMs,
                        boolean force, boolean rollback, boolean dryRun, boolean help, Path credentials,
                        String reason, String operator, Path auditFile, String releaseGroup,
                        String minClientAsset, String minClientVersion) {
            this.unitId = unitId;
            this.targetNodeId = targetNodeId;
            this.epoch = epoch;
            this.timeoutMs = timeoutMs;
            this.pollMs = pollMs;
            this.force = force;
            this.rollback = rollback;
            this.dryRun = dryRun;
            this.help = help;
            this.credentials = credentials;
            this.reason = reason;
            this.operator = operator;
            this.auditFile = auditFile;
            this.releaseGroup = releaseGroup;
            this.minClientAsset = minClientAsset;
            this.minClientVersion = minClientVersion;
        }

        static Options parse(String[] args) {
            int unit = -1;
            int target = -1;
            long epoch = -1L;
            long timeout = 60_000L;
            long poll = 1_000L;
            boolean force = false;
            boolean rollback = false;
            boolean dryRun = false;
            boolean help = false;
            Path credentials = null;
            String reason = "";
            String operator = System.getProperty("user.name", "unknown");
            Path auditFile = Paths.get("placement-audit.jsonl");
            String releaseGroup = "";
            String minClientAsset = "";
            String minClientVersion = "";
            for (String arg : args) {
                if ("--help".equals(arg) || "-h".equals(arg)) {
                    help = true;
                } else if ("--force".equals(arg)) {
                    force = true;
                } else if ("--rollback".equals(arg)) {
                    rollback = true;
                } else if ("--dry-run".equals(arg)) {
                    dryRun = true;
                } else if (arg.startsWith("--unit=")) {
                    unit = parseInt(arg, "--unit=", "单元 id");
                } else if (arg.startsWith("--target=")) {
                    target = parseInt(arg, "--target=", "目标节点 id");
                } else if (arg.startsWith("--epoch=")) {
                    epoch = parseLong(arg, "--epoch=", "期望代次");
                } else if (arg.startsWith("--timeout-ms=")) {
                    timeout = parseLong(arg, "--timeout-ms=", "超时");
                } else if (arg.startsWith("--poll-ms=")) {
                    poll = parseLong(arg, "--poll-ms=", "轮询间隔");
                } else if (arg.startsWith("--credentials=")) {
                    credentials = Paths.get(arg.substring("--credentials=".length()).trim());
                } else if (arg.startsWith("--reason=")) {
                    reason = arg.substring("--reason=".length()).trim();
                } else if (arg.startsWith("--operator=")) {
                    String value = arg.substring("--operator=".length()).trim();
                    if (!value.isEmpty()) {
                        operator = value;
                    }
                } else if (arg.startsWith("--audit-file=")) {
                    auditFile = Paths.get(arg.substring("--audit-file=".length()).trim());
                } else if (arg.startsWith("--release-group=")) {
                    releaseGroup = arg.substring("--release-group=".length()).trim();
                } else if (arg.startsWith("--min-client-asset=")) {
                    minClientAsset = arg.substring("--min-client-asset=".length()).trim();
                } else if (arg.startsWith("--min-client-version=")) {
                    minClientVersion = arg.substring("--min-client-version=".length()).trim();
                } else {
                    throw new IllegalArgumentException("未知参数：" + arg);
                }
            }
            if (help) {
                return new Options(-1, -1, -1, timeout, poll, force, rollback, dryRun, true, credentials,
                        reason, operator, auditFile, releaseGroup, minClientAsset, minClientVersion);
            }
            if (unit <= 0) {
                throw new IllegalArgumentException("--unit 必须为正");
            }
            if (target <= 0) {
                throw new IllegalArgumentException("--target 必须为正");
            }
            if (timeout <= 0) {
                throw new IllegalArgumentException("--timeout-ms 必须为正");
            }
            if (poll <= 0) {
                throw new IllegalArgumentException("--poll-ms 必须为正");
            }
            if (!dryRun && reason.isEmpty()) {
                throw new IllegalArgumentException("--reason 必填（写审计；dry-run 可不填）");
            }
            if (releaseGroup.isEmpty()) {
                throw new IllegalArgumentException("--release-group 必填（路由快照的目标进程组）");
            }
            if (minClientAsset.isEmpty()) {
                throw new IllegalArgumentException("--min-client-asset 必填（登录期客户端资源门槛）");
            }
            if (force && rollback) {
                throw new IllegalArgumentException("--force 与 --rollback 不能同时使用");
            }
            return new Options(unit, target, epoch, timeout, poll, force, rollback, dryRun, false,
                    credentials, reason, operator, auditFile, releaseGroup, minClientAsset, minClientVersion);
        }

        private static int parseInt(String arg, String prefix, String what) {
            try {
                return Integer.parseInt(arg.substring(prefix.length()).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(what + " 不是数字：" + arg);
            }
        }

        private static long parseLong(String arg, String prefix, String what) {
            try {
                return Long.parseLong(arg.substring(prefix.length()).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(what + " 不是数字：" + arg);
            }
        }
    }
}
