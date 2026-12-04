package com.zyd.game.gameserver.ops;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * <b>物品命令「原子提交 / 持久幂等」对照实验</b>（ITEM03 的前置，不是产品代码）。
 *
 * <h2>要回答的问题</h2>
 * 一次命令要改同一个用户的多个物品行，并且必须在「应答丢失后重发」时<b>不重复生效</b>。
 * MySQL 5.7 上有四条可行路线，本探针把它们放在一起量，给出可判定的对照表：
 *
 * <ul>
 *   <li><b>A 两语句无事务</b>：先写命令表（claim），再改持有量。第二条失败时，
 *       命令表已有记录 → 重发被去重挡住 → <b>命令永久丢失</b>；</li>
 *   <li><b>B 单语句多行、无命令表</b>：一条 {@code INSERT ... ON DUPLICATE KEY UPDATE} 改完所有行，
 *       单语句本身原子；但没有幂等痕迹，<b>重发会再加一遍</b>；</li>
 *   <li><b>C 单语句 + 行上记最近命令 id</b>：用
 *       {@code Amount = IF(LastCommandId = ?, Amount, Amount + ?)} 挡住重复累加。
 *       只记得住<b>最近一次</b> → 「先命令1、再命令2、再重发命令1」会再加一遍；</li>
 *   <li><b>D 显式事务</b>：claim + 多行更新 + commit，回滚即无半成功，重发被命令表挡住。
 *       代价是与「游戏服不用显式事务」的既有约定冲突（行锁与连接占用时间变长）。</li>
 * </ul>
 *
 * <h2>怎么跑</h2>
 * <pre>
 * java -Dplatform.db.properties=&lt;指向 platform_item 的 properties&gt; \
 *      -cp &lt;mainserver runtime classpath&gt; com.zyd.game.gameserver.ops.ItemCommitExperiment
 * </pre>
 * 表结构见 {@code db/history/2026-11-25/98-item-commit-experiment.sql}（已退役的实验夹具，先手工执行）。
 *
 * <h2>输出</h2>
 * 每个方案一行 {@code RESULT scenario=A lost=true ...}，最后一行为
 * {@code EXPERIMENT_DONE}。判据是这些布尔值，不是时间 —— 时间在这里不可比
 * （本机、单连接、数据量小）。
 *
 * <h2>不做什么</h2>
 * 不写产品代码、不改 {@code user_item}、不给结论表之外的推荐 —— 那是设计文档的事。
 * 探针只负责把「每种方案在真实库上的行为」摊开。
 */
public final class ItemCommitExperiment {

    private static final long USER_ID = 990101L;

    /** 并发实验专用用户：与其它场景分开，避免互相干扰。 */
    private static final long CONCURRENT_USER_ID = 990102L;

    private static final int DEFINE_ID_1 = 1;

    private static final int DEFINE_ID_2 = 2;

    private ItemCommitExperiment() {
    }

    public static void main(String[] args) throws Exception {
        Properties properties = loadProperties();
        // 驱动要先加载：MariaDB 驱动在有 META-INF/services 的情况下可以自动发现，
        // 但本机 properties 里可能写的是 MySQL 原生驱动（部署方自备），显式加载更稳。
        Class.forName(properties.getProperty("driver", "org.mariadb.jdbc.Driver"));
        try (Connection connection = DriverManager.getConnection(
                properties.getProperty("url"),
                properties.getProperty("user"),
                properties.getProperty("password"))) {
            connection.setAutoCommit(true);
            reset(connection);

            scenarioA(connection);
            scenarioB(connection);
            scenarioC(connection);
            scenarioD(connection);
            scenarioE(connection);
            scenarioF(connection);
            scenarioG(properties);

            System.out.println("EXPERIMENT_DONE");
        }
    }

    // ------------------------------------------------------------------ A

    /**
     * A：两语句无事务。claim 成功后第二条注入失败，重发被去重挡住。
     *
     * <p>注入方式：第二条 SQL 故意写错表名 —— 这模拟「进程在两条语句之间崩溃 / 库拒绝写入」，
     * 而不是模拟网络问题（那不影响库内状态）。
     */
    private static void scenarioA(Connection connection) throws SQLException {
        String commandId = "A-1";
        boolean claimed = claim(connection, commandId, USER_ID, digest("A", USER_ID));
        boolean applied = false;
        try {
            applyPlain(connection, USER_ID, DEFINE_ID_1, 100L, "exp_item_plain_missing_table");
        } catch (SQLException expected) {
            applied = false;
        }
        // 重发：命令表里已有 A-1 → 去重挡住 → 这次命令的 100 永远不会生效。
        boolean replayBlocked = !claim(connection, commandId, USER_ID, digest("A", USER_ID));
        long amount = amountOf(connection, "exp_item_plain", USER_ID, DEFINE_ID_1);

        System.out.println("RESULT scenario=A claimed=" + claimed + " applied=" + applied
                + " replayBlocked=" + replayBlocked + " amount=" + amount
                + " lost=" + (replayBlocked && amount == 0));
    }

    // ------------------------------------------------------------------ B

    /** B：单语句多行，原子但无幂等；重发直接再加一遍。 */
    private static void scenarioB(Connection connection) throws SQLException {
        long first = applyMultiRowPlain(connection, USER_ID, 100L);
        long second = applyMultiRowPlain(connection, USER_ID, 100L);

        long row1 = amountOf(connection, "exp_item_plain", USER_ID, DEFINE_ID_1);
        long row2 = amountOf(connection, "exp_item_plain", USER_ID, DEFINE_ID_2);

        System.out.println("RESULT scenario=B firstApplied=" + first + " secondApplied=" + second
                + " row1=" + row1 + " row2=" + row2
                + " replayDoubleCounts=" + (row1 == 200L && row2 == 200L));
    }

    // ------------------------------------------------------------------ C

    /** C：单语句 + 行上记最近命令 id：同一命令重发不加，但历史命令重放挡不住。 */
    private static void scenarioC(Connection connection) throws SQLException {
        applyGuarded(connection, USER_ID, DEFINE_ID_1, "C-1", 50L);
        applyGuarded(connection, USER_ID, DEFINE_ID_1, "C-1", 50L);
        long afterSameCommand = amountOf(connection, "exp_item_guarded", USER_ID, DEFINE_ID_1);

        applyGuarded(connection, USER_ID, DEFINE_ID_1, "C-2", 30L);
        // 重放 C-1（此时行上记的是 C-2）
        applyGuarded(connection, USER_ID, DEFINE_ID_1, "C-1", 50L);
        long afterOldCommandReplay = amountOf(connection, "exp_item_guarded", USER_ID, DEFINE_ID_1);

        System.out.println("RESULT scenario=C afterSameCommand=" + afterSameCommand
                + " afterOldCommandReplay=" + afterOldCommandReplay
                + " sameCommandIdempotent=" + (afterSameCommand == 50L)
                + " oldCommandReplayDoubleCounts=" + (afterOldCommandReplay == 130L));
    }

    // ------------------------------------------------------------------ D

    /** D：显式事务。第二条失败则整体回滚，重发被命令表挡住。 */
    private static void scenarioD(Connection connection) throws SQLException {
        // 先清干净：B 已经在同一张表里写过 200，不清会把「回滚后应为 0」的判断弄错。
        reset(connection);
        String commandId = "D-1";
        boolean rolledBack;
        connection.setAutoCommit(false);
        try {
            if (!claim(connection, commandId, USER_ID, digest("D", USER_ID))) {
                throw new IllegalStateException("命令已存在，不该走到这里");
            }
            applyPlain(connection, USER_ID, DEFINE_ID_1, 77L, "exp_item_plain");
            // 同一次命令的第二行故意失败（表名写错），验证整事务回滚。
            applyPlain(connection, USER_ID, DEFINE_ID_2, 88L, "exp_item_plain_missing_table");
            connection.commit();
            rolledBack = false;
        } catch (SQLException expected) {
            connection.rollback();
            rolledBack = true;
        } finally {
            connection.setAutoCommit(true);
        }

        long row1 = amountOf(connection, "exp_item_plain", USER_ID, DEFINE_ID_1);
        boolean commandGone = !commandExists(connection, commandId);

        System.out.println("RESULT scenario=D rolledBack=" + rolledBack
                + " row1AfterRollback=" + row1 + " commandRowRolledBack=" + commandGone
                + " atomic=" + (rolledBack && row1 == 0L && commandGone));
    }

    // -------------------------------------------------------------- SQL 片段

    private static boolean claim(Connection connection, String commandId, long userId, String digest)
            throws SQLException {
        String sql = "INSERT IGNORE INTO exp_command(CommandId, UserId, PayloadDigest, State, AppliedAtMs)"
                + " VALUES(?, ?, ?, 'APPLIED', ?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, commandId);
            statement.setLong(2, userId);
            statement.setString(3, digest);
            statement.setLong(4, System.currentTimeMillis());
            return statement.executeUpdate() == 1;
        }
    }

    /** 单行累加（表名可注入，用来制造失败）。 */
    private static void applyPlain(Connection connection, long userId, int defineId, long delta, String table)
            throws SQLException {
        String sql = "INSERT INTO " + table + "(UserId, DefineId, Amount) VALUES(?, ?, ?)"
                + " ON DUPLICATE KEY UPDATE Amount = Amount + VALUES(Amount)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, userId);
            statement.setInt(2, defineId);
            statement.setLong(3, delta);
            statement.executeUpdate();
        }
    }

    /**
     * 一条语句改两行：多行 VALUES 是<b>单条语句</b>，InnoDB 保证语句级原子。
     *
     * @return 受影响行数（MySQL 的 upsert 语义：插入 1、更新 2，所以这里只用于「确实执行了」）
     */
    private static long applyMultiRowPlain(Connection connection, long userId, long delta) throws SQLException {
        String sql = "INSERT INTO exp_item_plain(UserId, DefineId, Amount) VALUES(?, ?, ?), (?, ?, ?)"
                + " ON DUPLICATE KEY UPDATE Amount = Amount + VALUES(Amount)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, userId);
            statement.setInt(2, DEFINE_ID_1);
            statement.setLong(3, delta);
            statement.setLong(4, userId);
            statement.setInt(5, DEFINE_ID_2);
            statement.setLong(6, delta);
            return statement.executeUpdate();
        }
    }

    /**
     * 条件累加：行上记的 LastCommandId 与本命令不同才加。
     *
     * <p>这是方案 C 的全部技巧 —— {@code ON DUPLICATE KEY UPDATE} 里用 {@code IF} 做条件，
     * 因为 MySQL 不允许在冲突分支上写 {@code WHERE}。
     */
    private static void applyGuarded(Connection connection, long userId, int defineId, String commandId,
                                    long delta) throws SQLException {
        String sql = "INSERT INTO exp_item_guarded(UserId, DefineId, Amount, LastCommandId)"
                + " VALUES(?, ?, ?, ?)"
                + " ON DUPLICATE KEY UPDATE"
                + " Amount = IF(LastCommandId = VALUES(LastCommandId), Amount, Amount + VALUES(Amount)),"
                + " LastCommandId = VALUES(LastCommandId)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, userId);
            statement.setInt(2, defineId);
            statement.setLong(3, delta);
            statement.setString(4, commandId);
            statement.executeUpdate();
        }
    }

    // -------------------------------------------------------------- E / F

    /**
     * E：<b>追加流水 + 唯一键去重</b>（单语句，无事务）。
     *
     * <p>这是「游戏服不用事务」这条约束下唯一看得过去的方向：把命令幂等键放进<b>唯一键</b>，
     * 于是一次命令的多行写入是<b>一条</b> INSERT（语句级原子），重放会撞唯一键 ——
     * 既不需要命令表，也不需要事务。
     *
     * <p>要证三件事：① 多行写入是原子的（第二行非法 → 一行都不落）；
     * ② 重放撞唯一键（可识别，而不是静默成功）；③ 撞键后读到的仍是第一次的结果（不加倍）。
     */
    private static void scenarioE(Connection connection) throws SQLException {
        boolean firstAccepted = appendCommand(connection, "E-1", USER_ID, 100L);
        boolean replayAccepted = appendCommand(connection, "E-1", USER_ID, 100L);
        long afterReplay = sumLedger(connection, USER_ID, DEFINE_ID_1);

        // 第二行非法（Delta 为 NULL、列 NOT NULL）：整条语句必须一行都不落。
        boolean brokenAccepted = appendBrokenCommand(connection, "E-2", USER_ID);
        long brokenRows = ledgerRows(connection, "E-2");

        System.out.println("RESULT scenario=E firstAccepted=" + firstAccepted
                + " replayAccepted=" + replayAccepted
                + " amountAfterReplay=" + afterReplay
                + " replayDetected=" + (!replayAccepted)
                + " atomicMultiRow=" + (!brokenAccepted && brokenRows == 0L));
    }

    /**
     * F：<b>流水压缩 + 读路径</b>（压缩是单条 INSERT ... SELECT，无事务）。
     *
     * <p>只追加会让表无限增长。压缩把「某用户某定义到当前水位为止的合计」写成一行快照，
     * 唯一键含水位 → 重复压缩幂等；读路径 = 最近快照 + 水位之后的增量。
     *
     * <p>要证：① 压缩前后读到的合计不变；② 同一水位重复压缩不改变结果；
     * ③ 压缩之后再写的新命令仍能被读到（水位之后的部分）。
     */
    private static void scenarioF(Connection connection) throws SQLException {
        long beforeCompact = readAmount(connection, USER_ID, DEFINE_ID_1);
        compact(connection, USER_ID);
        long afterCompact = readAmount(connection, USER_ID, DEFINE_ID_1);
        compact(connection, USER_ID);
        long afterSecondCompact = readAmount(connection, USER_ID, DEFINE_ID_1);

        appendCommand(connection, "F-1", USER_ID, 25L);
        long afterNewCommand = readAmount(connection, USER_ID, DEFINE_ID_1);

        System.out.println("RESULT scenario=F beforeCompact=" + beforeCompact
                + " afterCompact=" + afterCompact
                + " afterSecondCompact=" + afterSecondCompact
                + " afterNewCommand=" + afterNewCommand
                + " compactionStable=" + (beforeCompact == afterCompact && afterCompact == afterSecondCompact)
                + " newCommandVisible=" + (afterNewCommand == afterSecondCompact + 25L));
    }

    /**
     * G：<b>同用户并发下的超发</b>（写路径上线前的硬门槛）。
     *
     * <p>两条对照，参数完全相同（8 线程 × 每线程 25 次、上限 100、每次 +1）：
     *
     * <ul>
     *   <li><b>G1 无串行上下文</b>：每个线程自己「读当前合计 → 判上限 → 追加流水」。
     *       唯一键只挡重复命令，挡不住不同命令同时通过那个判断 —— 这就是「读与写之间的窗口」；</li>
     *   <li><b>G2 同一用户串行</b>：把「读 → 判 → 写」放进按 userId 的串行上下文
     *       （本实验用一个锁模拟所有者进程里的那条队列）。</li>
     * </ul>
     *
     * <p>判据是<b>最终合计有没有超过上限</b>，不是吞吐。吞吐在这里不可比：
     * 本机单进程、无网络、无限额与业务校验，只能说明「串行化没有把这件事变得不可行」。
     */
    private static void scenarioG(Properties properties) throws Exception {
        int threads = 8;
        int perThread = 25;
        int limit = 100;
        long delta = 1L;

        GResult fast = runConcurrent(properties, threads, perThread, limit, delta, false, 0);
        GResult realistic = runConcurrent(properties, threads, perThread, limit, delta, false, 1);
        GResult serial = runConcurrent(properties, threads, perThread, limit, delta, true, 1);

        System.out.println("RESULT scenario=G1 serialized=false thinkMs=0 threads=" + threads
                + " perThread=" + perThread + " limit=" + limit
                + " accepted=" + fast.accepted + " final=" + fast.finalAmount
                + " overshoot=" + (fast.finalAmount > limit) + " elapsedMs=" + fast.elapsedMs);
        System.out.println("RESULT scenario=G2 serialized=false thinkMs=1 threads=" + threads
                + " perThread=" + perThread + " limit=" + limit
                + " accepted=" + realistic.accepted + " final=" + realistic.finalAmount
                + " overshoot=" + (realistic.finalAmount > limit) + " elapsedMs=" + realistic.elapsedMs);
        System.out.println("RESULT scenario=G3 serialized=true thinkMs=1 threads=" + threads
                + " perThread=" + perThread + " limit=" + limit
                + " accepted=" + serial.accepted + " final=" + serial.finalAmount
                + " overshoot=" + (serial.finalAmount > limit) + " elapsedMs=" + serial.elapsedMs);
    }

    /**
     * 跑一轮并发写入。
     *
     * @param serialized  {@code true} = 按 userId 串行（模拟所有者进程里的串行上下文）
     * @param thinkMillis 读与写之间的「处理耗时」。真实处理器在这里还会做定义查找、
     *                    上限计算与摘要校验；不放这段时间，竞态窗口只有一次 INSERT 那么宽，
     *                    测出来的就只是「这台机器恰好没撞上」，而不是「没有竞态」
     */
    private static GResult runConcurrent(Properties properties, int threads, int perThread, int limit,
                                         long delta, boolean serialized, int thinkMillis) throws Exception {
        resetLedger(properties, CONCURRENT_USER_ID);
        java.util.concurrent.atomic.AtomicInteger accepted = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.locks.ReentrantLock serial = new java.util.concurrent.locks.ReentrantLock();
        long start = System.currentTimeMillis();

        Thread[] workers = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            int threadIndex = t;
            workers[t] = new Thread(() -> {
                String url = properties.getProperty("url");
                String user = properties.getProperty("user");
                String password = properties.getProperty("password");
                try (Connection connection = DriverManager.getConnection(url, user, password)) {
                    for (int n = 0; n < perThread; n++) {
                        String commandId = "G-" + (serialized ? "S" : "P") + "-" + threadIndex + "-" + n;
                        if (serialized) {
                            serial.lock();
                        }
                        try {
                            long current = sumLedger(connection, CONCURRENT_USER_ID, DEFINE_ID_1);
                            if (thinkMillis > 0) {
                                // 真实处理器在「读」与「写」之间还有定义查找、上限计算与摘要校验。
                                // 不模拟这段时间，竞态窗口只有一次 INSERT 那么宽，
                                // 测出来的是「这台机器恰好没撞上」，而不是「没有竞态」。
                                Thread.sleep(thinkMillis);
                            }
                            if (current + delta > limit) {
                                continue;
                            }
                            if (appendOne(connection, commandId, CONCURRENT_USER_ID, DEFINE_ID_1, delta)) {
                                accepted.incrementAndGet();
                            }
                        } finally {
                            if (serialized) {
                                serial.unlock();
                            }
                        }
                    }
                } catch (SQLException e) {
                    System.err.println("RESULT scenario=G workerFailed=" + e.getMessage());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    System.err.println("RESULT scenario=G workerInterrupted=" + e.getMessage());
                }
            }, "g-worker-" + t);
            workers[t].start();
        }
        for (Thread worker : workers) {
            worker.join();
        }
        long elapsed = System.currentTimeMillis() - start;

        try (Connection verify = DriverManager.getConnection(properties.getProperty("url"),
                properties.getProperty("user"), properties.getProperty("password"))) {
            return new GResult(accepted.get(), sumLedger(verify, CONCURRENT_USER_ID, DEFINE_ID_1), elapsed);
        }
    }

    private static void resetLedger(Properties properties, long userId) throws SQLException {
        try (Connection connection = DriverManager.getConnection(properties.getProperty("url"),
                properties.getProperty("user"), properties.getProperty("password"));
             PreparedStatement statement = connection.prepareStatement(
                     "DELETE FROM exp_ledger WHERE UserId = ?")) {
            statement.setLong(1, userId);
            statement.executeUpdate();
        }
    }

    /** 追加一条单行命令（唯一键是 (CommandId, DefineId)）。 */
    private static boolean appendOne(Connection connection, String commandId, long userId, int defineId,
                                     long delta) throws SQLException {
        String sql = "INSERT INTO exp_ledger(CommandId, UserId, DefineId, Delta) VALUES(?, ?, ?, ?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, commandId);
            statement.setLong(2, userId);
            statement.setInt(3, defineId);
            statement.setLong(4, delta);
            statement.executeUpdate();
            return true;
        } catch (SQLIntegrityConstraintViolationException duplicate) {
            return false;
        }
    }

    private record GResult(int accepted, long finalAmount, long elapsedMs) {
    }

    /**
     * 追加一条命令的两行（define1 与 define2）。
     *
     * @return {@code true} = 接受；{@code false} = 撞唯一键（这条命令已经写过）
     */
    private static boolean appendCommand(Connection connection, String commandId, long userId, long delta)
            throws SQLException {
        String sql = "INSERT INTO exp_ledger(CommandId, UserId, DefineId, Delta)"
                + " VALUES(?, ?, ?, ?), (?, ?, ?, ?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, commandId);
            statement.setLong(2, userId);
            statement.setInt(3, DEFINE_ID_1);
            statement.setLong(4, delta);
            statement.setString(5, commandId);
            statement.setLong(6, userId);
            statement.setInt(7, DEFINE_ID_2);
            statement.setLong(8, delta);
            statement.executeUpdate();
            return true;
        } catch (SQLIntegrityConstraintViolationException duplicate) {
            // 撞唯一键 = 这条命令已经生效过。调用方应据此去读第一次的结果，而不是重试。
            return false;
        }
    }

    /** 故意让第二行非法：验证语句级原子（一行都不落）。 */
    private static boolean appendBrokenCommand(Connection connection, String commandId, long userId)
            throws SQLException {
        String sql = "INSERT INTO exp_ledger(CommandId, UserId, DefineId, Delta)"
                + " VALUES(?, ?, ?, ?), (?, ?, ?, NULL)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, commandId);
            statement.setLong(2, userId);
            statement.setInt(3, DEFINE_ID_1);
            statement.setLong(4, 5L);
            statement.setString(5, commandId);
            statement.setLong(6, userId);
            statement.setInt(7, DEFINE_ID_2);
            statement.executeUpdate();
            return true;
        } catch (SQLException expected) {
            return false;
        }
    }

    /** 压缩：单条 INSERT ... SELECT，把「到当前水位为止的合计」写成快照。 */
    private static void compact(Connection connection, long userId) throws SQLException {
        String sql = "INSERT INTO exp_snapshot(UserId, DefineId, UpToSeq, Amount)"
                + " SELECT UserId, DefineId, MAX(Seq), SUM(Delta) FROM exp_ledger"
                + " WHERE UserId = ? GROUP BY UserId, DefineId"
                + " ON DUPLICATE KEY UPDATE Amount = VALUES(Amount)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, userId);
            statement.executeUpdate();
        }
    }

    /** 读路径：最近快照 + 水位之后的增量。 */
    private static long readAmount(Connection connection, long userId, int defineId) throws SQLException {
        long watermark = 0L;
        long snapshotAmount = 0L;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT UpToSeq, Amount FROM exp_snapshot WHERE UserId = ? AND DefineId = ?"
                        + " ORDER BY UpToSeq DESC LIMIT 1")) {
            statement.setLong(1, userId);
            statement.setInt(2, defineId);
            try (ResultSet rs = statement.executeQuery()) {
                if (rs.next()) {
                    watermark = rs.getLong(1);
                    snapshotAmount = rs.getLong(2);
                }
            }
        }
        long pending = 0L;
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COALESCE(SUM(Delta), 0) FROM exp_ledger"
                        + " WHERE UserId = ? AND DefineId = ? AND Seq > ?")) {
            statement.setLong(1, userId);
            statement.setInt(2, defineId);
            statement.setLong(3, watermark);
            try (ResultSet rs = statement.executeQuery()) {
                if (rs.next()) {
                    pending = rs.getLong(1);
                }
            }
        }
        return snapshotAmount + pending;
    }

    private static long sumLedger(Connection connection, long userId, int defineId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COALESCE(SUM(Delta), 0) FROM exp_ledger WHERE UserId = ? AND DefineId = ?")) {
            statement.setLong(1, userId);
            statement.setInt(2, defineId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static long ledgerRows(Connection connection, String commandId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM exp_ledger WHERE CommandId = ?")) {
            statement.setString(1, commandId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static long amountOf(Connection connection, String table, long userId, int defineId)
            throws SQLException {
        String sql = "SELECT Amount FROM " + table + " WHERE UserId = ? AND DefineId = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, userId);
            statement.setInt(2, defineId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }

    private static boolean commandExists(Connection connection, String commandId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM exp_command WHERE CommandId = ?")) {
            statement.setString(1, commandId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void reset(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("DELETE FROM exp_item_plain WHERE UserId = " + USER_ID);
            statement.executeUpdate("DELETE FROM exp_item_guarded WHERE UserId = " + USER_ID);
            statement.executeUpdate("DELETE FROM exp_command WHERE UserId = " + USER_ID);
            // E/F 的两张表也清：实验要能重复跑出同样的数字。
            statement.executeUpdate("DELETE FROM exp_ledger WHERE UserId = " + USER_ID);
            statement.executeUpdate("DELETE FROM exp_snapshot WHERE UserId = " + USER_ID);
        }
    }

    private static String digest(String commandId, long userId) {
        MessageDigest sha;
        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (java.security.NoSuchAlgorithmException e) {
            // JDK 必然提供 SHA-256；真没有就说明运行环境坏了，不该在这里设计降级路径。
            throw new IllegalStateException("JVM 没有 SHA-256", e);
        }
        byte[] bytes = sha.digest((commandId + "|" + userId).getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }

    private static Properties loadProperties() {
        String path = System.getProperty("platform.db.properties");
        if (path == null || path.isBlank()) {
            System.err.println("缺少 -Dplatform.db.properties=<指向 platform_item 的 properties>"
                    + "（键 url/user/password/driver），表结构见 db/history/2026-11-25/98-item-commit-experiment.sql");
            System.exit(2);
        }
        Path file = Path.of(path);
        if (!Files.isRegularFile(file)) {
            System.err.println("properties 文件不存在：" + file);
            System.exit(2);
        }
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            properties.load(in);
        } catch (Exception e) {
            System.err.println("读不了 properties：" + file + " -> " + e);
            System.exit(2);
        }
        List<String> missing = new ArrayList<>();
        if (properties.getProperty("url") == null) {
            missing.add("url");
        }
        if (!missing.isEmpty()) {
            System.err.println("properties 缺键：" + missing);
            System.exit(2);
        }
        return properties;
    }
}
