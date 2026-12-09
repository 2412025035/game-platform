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

/**
 * <b>合服单元手工切主（P1c 的控制面过渡入口）</b>：把 {@code game_unit_lease} 从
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
 * <h2>为什么每一步都带 expected epoch</h2>
 * 两个运维同时对同一单元切主时，后一个的 {@code expectedEpoch} 已经过期，条件更新影响 0 行，
 * 工具报错而不是把前一个刚切好的结果覆盖掉。
 *
 * <h2>超时与强切</h2>
 * 旧主在 {@code --timeout-ms} 内没有上报 FLUSHED（用户没走完 / 刷库失败）时，工具<b>失败退出</b>，
 * 不自动强切。确认可以接受丢未刷数据后再用 {@code --force}：跳过等待，直接推进 epoch 与 owner。
 *
 * <h2>用法</h2>
 * <pre>{@code
 * java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
 *      -cp "ops-toolkit/target/classes;ops-toolkit/target/cp.txt;<驱动 jar>" \
 *      com.zyd.game.gameserver.ops.PlacementSwitchover \
 *      --credentials=C:/secure/resource-db.properties \
 *      --unit=70 --target=2 [--epoch=5] [--timeout-ms=60000] [--poll-ms=1000] [--dry-run] [--force]
 * }</pre>
 *
 * <p><b>凭据</b>：{@code --credentials} 缺省取 {@link OpsEnv#dbProperties()}；文件键
 * {@code url} / {@code user} / {@code password} / 可选 {@code driver}。口令只从仓库外读。
 *
 * <p><b>并发</b>：单次进程；数据库条件更新保证并发切主只有一个成功。
 */
public final class PlacementSwitchover {

    private static final String SELECT_LEASE =
            "SELECT OwnerNodeId,OwnerEpoch,State FROM `game_unit_lease` WHERE ZoneResourceId=?";

    private static final String MARK_DRAINING =
            "UPDATE `game_unit_lease` SET State='DRAINING', UpdatedAtMs=?"
                    + " WHERE ZoneResourceId=? AND OwnerEpoch=? AND State='ACTIVE'";

    private static final String COMPLETE_HANDOFF =
            // LeaseExpireAtMs=0 = 当前不续租；接入租约续期后改为 now + ttl。
            "UPDATE `game_unit_lease` SET OwnerNodeId=?, OwnerEpoch=OwnerEpoch+1, State='ACTIVE',"
                    + " LeaseExpireAtMs=0, UpdatedAtMs=?"
                    + " WHERE ZoneResourceId=? AND OwnerEpoch=? AND State='FLUSHED'";

    private static final String FORCE_HANDOFF =
            "UPDATE `game_unit_lease` SET OwnerNodeId=?, OwnerEpoch=OwnerEpoch+1, State='ACTIVE',"
                    + " LeaseExpireAtMs=0, UpdatedAtMs=?"
                    + " WHERE ZoneResourceId=? AND OwnerEpoch=?";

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

        Lease current = readLease(jdbc, options.unitId);
        if (current == null) {
            throw new IllegalArgumentException("game_unit_lease 里没有 ZoneResourceId=" + options.unitId
                    + " 的行：先接入租约表（06-resource.schema.sql）并写入初始 ACTIVE 行");
        }
        long expectedEpoch = options.epoch > 0 ? options.epoch : current.ownerEpoch;
        System.out.println("SWITCHOVER_CURRENT unit=" + options.unitId + " owner=" + current.ownerNodeId
                + " epoch=" + current.ownerEpoch + " state=" + current.state
                + " expectedEpoch=" + expectedEpoch + " target=" + options.targetNodeId);
        if (current.ownerNodeId == options.targetNodeId && current.state.equals("ACTIVE")
                && current.ownerEpoch == expectedEpoch + 1) {
            System.out.println("SWITCHOVER_ALREADY_DONE：目标节点已经是 owner（epoch=" + current.ownerEpoch + "）");
            return;
        }

        if (options.force) {
            if (options.dryRun) {
                System.out.println("SWITCHOVER_DRY_RUN force：跳过 DRAINING/FLUSHED，直接 owner="
                        + options.targetNodeId + " epoch=" + (expectedEpoch + 1));
                return;
            }
            int updated = jdbc.update(FORCE_HANDOFF, Integer.valueOf(options.targetNodeId),
                    Long.valueOf(System.currentTimeMillis()), Integer.valueOf(options.unitId),
                    Long.valueOf(expectedEpoch));
            requireUpdated(updated, "强制切主", options.unitId, expectedEpoch, jdbc);
            System.out.println("SWITCHOVER_FORCED owner=" + options.targetNodeId
                    + " epoch=" + (expectedEpoch + 1) + "（跳过了 FLUSHED；未刷数据可能丢失）");
            return;
        }

        if (!current.state.equals("DRAINING") && !current.state.equals("FLUSHED")) {
            if (options.dryRun) {
                System.out.println("SWITCHOVER_DRY_RUN 正常切主：ACTIVE → DRAINING → 等 FLUSHED → owner="
                        + options.targetNodeId + " epoch=" + (expectedEpoch + 1));
                return;
            }
            int updated = jdbc.update(MARK_DRAINING, Long.valueOf(System.currentTimeMillis()),
                    Integer.valueOf(options.unitId), Long.valueOf(expectedEpoch));
            if (updated == 0) {
                Lease latest = readLease(jdbc, options.unitId);
                throw new IllegalStateException("置 DRAINING 影响 0 行（期望 epoch=" + expectedEpoch
                        + "）；当前=" + describe(latest) + "。有人先切了，或 epoch 写错");
            }
            System.out.println("SWITCHOVER_DRAINING unit=" + options.unitId + " epoch=" + expectedEpoch);
        } else if (options.dryRun) {
            System.out.println("SWITCHOVER_DRY_RUN 当前已是 " + current.state + "：只等 FLUSHED 后切 owner="
                    + options.targetNodeId + " epoch=" + (expectedEpoch + 1));
            return;
        }

        long deadline = System.currentTimeMillis() + options.timeoutMs;
        while (true) {
            Lease lease = readLease(jdbc, options.unitId);
            if (lease == null) {
                throw new IllegalStateException("轮询期间行消失了：unit=" + options.unitId);
            }
            if (lease.state.equals("FLUSHED")) {
                System.out.println("SWITCHOVER_FLUSHED unit=" + options.unitId + " epoch=" + lease.ownerEpoch);
                break;
            }
            if (lease.state.equals("FENCED")) {
                throw new IllegalStateException("单元已 FENCED（旧主失权）：不能按正常切主完成；"
                        + "确认数据后改用 --force");
            }
            if (lease.ownerEpoch != expectedEpoch) {
                throw new IllegalStateException("轮询期间 epoch 变了：expected=" + expectedEpoch
                        + " actual=" + lease.ownerEpoch + "（有人先切了）");
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new IllegalStateException("等待 FLUSHED 超时（" + options.timeoutMs + "ms）："
                        + "旧主可能用户没走完/刷库失败。看旧主日志的 <Drain> 行；确认可丢未刷数据后用 --force");
            }
            Thread.sleep(options.pollMs);
        }

        int updated = jdbc.update(COMPLETE_HANDOFF, Integer.valueOf(options.targetNodeId),
                Long.valueOf(System.currentTimeMillis()), Integer.valueOf(options.unitId),
                Long.valueOf(expectedEpoch));
        if (updated == 0) {
            Lease latest = readLease(jdbc, options.unitId);
            if (latest != null && latest.ownerNodeId == options.targetNodeId
                    && latest.ownerEpoch == expectedEpoch + 1 && latest.state.equals("ACTIVE")) {
                System.out.println("SWITCHOVER_ALREADY_DONE：目标节点已经是 owner（epoch=" + latest.ownerEpoch + "）");
                return;
            }
            throw new IllegalStateException("完成切主影响 0 行（期望 epoch=" + expectedEpoch
                    + " state=FLUSHED）；当前=" + describe(latest));
        }
        System.out.println("SWITCHOVER_DONE unit=" + options.unitId + " owner=" + options.targetNodeId
                + " epoch=" + (expectedEpoch + 1) + "（新主会在 2 秒内看到 ACTIVE 并重载区服）");
    }

    private static void requireUpdated(int updated, String action, int unitId, long expectedEpoch, Jdbc jdbc) {
        if (updated == 0) {
            throw new IllegalStateException(action + "影响 0 行（期望 epoch=" + expectedEpoch
                    + "）；当前=" + describe(readLease(jdbc, unitId)));
        }
    }

    private static Lease readLease(Jdbc jdbc, int unitId) {
        Optional<Lease> row = jdbc.queryOne(SELECT_LEASE,
                resultSet -> new Lease(resultSet.getInt("OwnerNodeId"),
                        resultSet.getLong("OwnerEpoch"), resultSet.getString("State")),
                Integer.valueOf(unitId));
        return row.orElse(null);
    }

    private static String describe(Lease lease) {
        return lease == null ? "无行"
                : "owner=" + lease.ownerNodeId + " epoch=" + lease.ownerEpoch + " state=" + lease.state;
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
        System.err.println("用法：PlacementSwitchover [--credentials=<properties>] --unit=<id> --target=<nodeId>");
        System.err.println("                        [--epoch=<expected>] [--timeout-ms=60000] [--poll-ms=1000]");
        System.err.println("                        [--dry-run] [--force]");
        System.err.println("  --unit       合服单元 id（game_unit_lease.ZoneResourceId）");
        System.err.println("  --target     目标节点 id（nodeconfig.NodeId）");
        System.err.println("  --epoch      期望代次；不写则读当前行");
        System.err.println("  --force      跳过 DRAINING/FLUSHED 等待，直接推进 epoch 与 owner（可能丢未刷数据）");
        System.err.println("  --dry-run    只打印计划，不写库");
    }

    private record Lease(int ownerNodeId, long ownerEpoch, String state) {
    }

    /** 参数（包内可见：用例只测解析，不连库）。 */
    static final class Options {

        final int unitId;

        final int targetNodeId;

        final long epoch;

        final long timeoutMs;

        final long pollMs;

        final boolean force;

        final boolean dryRun;

        final boolean help;

        final Path credentials;

        private Options(int unitId, int targetNodeId, long epoch, long timeoutMs, long pollMs,
                        boolean force, boolean dryRun, boolean help, Path credentials) {
            this.unitId = unitId;
            this.targetNodeId = targetNodeId;
            this.epoch = epoch;
            this.timeoutMs = timeoutMs;
            this.pollMs = pollMs;
            this.force = force;
            this.dryRun = dryRun;
            this.help = help;
            this.credentials = credentials;
        }

        static Options parse(String[] args) {
            int unit = -1;
            int target = -1;
            long epoch = -1L;
            long timeout = 60_000L;
            long poll = 1_000L;
            boolean force = false;
            boolean dryRun = false;
            boolean help = false;
            Path credentials = null;
            for (String arg : args) {
                if ("--help".equals(arg) || "-h".equals(arg)) {
                    help = true;
                } else if ("--force".equals(arg)) {
                    force = true;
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
                } else {
                    throw new IllegalArgumentException("未知参数：" + arg);
                }
            }
            if (help) {
                return new Options(-1, -1, -1, timeout, poll, force, dryRun, true, credentials);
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
            return new Options(unit, target, epoch, timeout, poll, force, dryRun, false, credentials);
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
