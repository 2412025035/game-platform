package com.zyd.game.rpc.warzone.publish;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.warzone.publish.PublicationSchedule;
import com.zyd.game.rpc.warzone.WarZoneQueryClient;
import com.zyd.game.rpc.warzone.store.JdbcWarZoneRuleSource;
import com.zyd.game.rpc.warzone.store.TestDatabases;

/**
 * <b>发布进程入口的端到端</b>：真进程（独立 JVM）+ 真库 + 真端口。
 *
 * <p><b>为什么必须起真进程</b>：{@link WarZonePublishProcess} 的全部价值就是「谁在何时 start/close」。
 * 在同一个 JVM 里调 {@code run(...)} 测不到三件事：退出码真的交给操作系统、shutdown hook 真的会跑、
 * 进程在 {@code --seconds} 到点后真的退得掉（非 daemon 线程忘了停时进程会阻塞 —— 那种问题
 * 只能靠 kill -9 收场，而单测里永远看不见）。
 *
 * <p><b>哪些用例不需要库</b>：用法错误（缺 {@code --config}、不认识的参数、文件不存在、配置非法）
 * 与「没有日志绑定就拒绝启动」都在连库之前就返回，所以它们在任何机器上都跑。
 *
 * <p><b>真库那条用例缺省跳过</b>（需要 {@code -Dplatform.db.properties}，见 {@link TestDatabases}）。
 * 它只碰两类库：{@code platform_warzone} 里自己建的 purpose 行，以及<b>测试库</b>
 * {@code platform_test_zone} —— 不会碰真实资源库（交接文件坑 128）。
 */
public class WarZonePublishProcessTest {

    private static final long DAY = 86_400_000L;

    private static final long CHILD_TIMEOUT_MS = 60_000L;

    private final List<Path> tempFiles = new ArrayList<>();

    private String purpose;

    private boolean databaseTouched;

    @Before
    public void newPurpose() {
        purpose = "proc-" + Long.toHexString(System.nanoTime());
    }

    @After
    public void cleanUp() throws SQLException, IOException {
        if (databaseTouched) {
            Jdbc jdbc = new Jdbc(TestDatabases.platform());
            jdbc.update("DELETE FROM warzone_rule_group WHERE Purpose = ?", purpose);
            jdbc.update("DELETE FROM warzone_rule WHERE Purpose = ?", purpose);
            for (String table : List.of("warzone_publication_zone", "warzone_publication_resource",
                    "warzone_publication", "warzone_revision")) {
                jdbc.update("DELETE FROM " + table + " WHERE Purpose = ?", purpose);
            }
            Jdbc fixture = new Jdbc(TestDatabases.fixtureSchema());
            fixture.update("DELETE FROM ZoneConfig");
            fixture.update("DELETE FROM ZoneResource");
        }
        for (Path file : tempFiles) {
            Files.deleteIfExists(file);
        }
        tempFiles.clear();
    }

    @Test
    public void helpShouldExitZeroAndPrintTheKeyTable() {
        Result result = runInProcess("--help");

        assertEquals(0, result.code());
        assertTrue("用法里必须给出 --config（否则使用者不知道要传什么）", result.out().contains("--config="));
        assertTrue("用法里必须说明 --seconds 的语义", result.out().contains("--seconds="));
        assertTrue("用法里必须给出人工发布模式（否则运维不知道怎么写）",
                result.out().contains("--manual-publish") && result.out().contains("--operator"));
        assertEquals("--help 不该往 stderr 写东西，实际：" + result.err(), "", result.err());
    }

    @Test
    public void manualPublishWithoutOperatorShouldExitTwo() {
        Result result = runInProcess("--config=x.properties", "--manual-publish");

        assertEquals("缺 --operator 是用法错误", 2, result.code());
        assertTrue("报错要指名缺的是 --operator，实际：" + result.err(), result.err().contains("--operator"));
    }

    @Test
    public void manualPublishShouldRejectSeconds() {
        Result result = runInProcess("--config=x.properties", "--manual-publish", "--operator=gm", "--seconds=5");

        assertEquals("--seconds 只用于常驻模式", 2, result.code());
        assertTrue(result.err().contains("--seconds"));
    }

    @Test
    public void manualOnlyFlagsWithoutTheSwitchShouldExitTwo() {
        Result result = runInProcess("--config=x.properties", "--operator=gm");

        assertEquals("只给 --operator 而不开 --manual-publish 不能被静默忽略（使用者会以为已经发过了）",
                2, result.code());
        assertTrue(result.err().contains("--manual-publish"));
    }

    @Test
    public void missingConfigShouldExitTwo() {
        Result result = runInProcess();

        assertEquals("用法错误必须是 2（脚本靠它区分「配置错」与「启动失败」）", 2, result.code());
        assertTrue(result.err().contains("--config"));
    }

    @Test
    public void unknownArgumentShouldExitTwo() {
        Result result = runInProcess("--config=x.properties", "--port=9527");

        assertEquals("不认识的参数不能被忽略（否则是静默空跑）", 2, result.code());
        assertTrue(result.err().contains("--port=9527"));
    }

    @Test
    public void missingFileShouldExitTwo() {
        Path missing = Path.of(System.getProperty("java.io.tmpdir"), "no-such-warzone-" + System.nanoTime()
                + ".properties");

        Result result = runInProcess("--config=" + missing);

        assertEquals(2, result.code());
        assertTrue("报错要带完整路径（相对路径会让人找错目录），实际：" + result.err(),
                result.err().contains(missing.toAbsolutePath().normalize().toString()));
    }

    @Test
    public void invalidConfigShouldExitTwoAndNameTheKeys() throws IOException {
        Path config = writeConfig("purpose=ranking\nzone=Mars/Base\n");

        Result result = runInProcess("--config=" + config);

        assertEquals(2, result.code());
        assertTrue("缺键要一次报全，实际：" + result.err(), result.err().contains("directory.url"));
        assertTrue("非法时区要指名键，实际：" + result.err(), result.err().contains("zone"));
    }

    /**
     * <b>没有 slf4j 绑定必须拒绝启动</b>。
     *
     * <p>做法是把 {@code slf4j-simple}（本模块的 test 作用域绑定）从子进程 classpath 里剔除 ——
     * 这是唯一能让真实 slf4j 落到 NOP 的办法。断言的是<b>报错内容</b>而不是退出码：
     * 去掉这条守卫后进程会继续往下走、最后因「连不上假库」也退出 1，
     * 只比退出码的话这条用例会假通过。
     */
    @Test
    public void shouldRefuseToStartWithoutALogBinding() throws Exception {
        Properties properties = completeProperties("jdbc:mysql://127.0.0.1:1/none", "app", "app", "app");
        Path config = writeConfig(toText(properties));
        String classpathWithoutBinding = classpath().stream()
                .filter(entry -> !entry.contains("slf4j-simple"))
                .collect(Collectors.joining(java.io.File.pathSeparator));
        assertTrue("剔除后 classpath 不能为空", !classpathWithoutBinding.isBlank());
        for (String binding : List.of("slf4j-simple", "logback-classic", "logback-core", "log4j-slf4j")) {
            assertTrue("剔除后仍有日志绑定「" + binding + "」—— 新增绑定时这条用例要跟着改，"
                            + "否则它测的就不是「没有绑定」了",
                    !classpathWithoutBinding.contains(binding));
        }

        try (Child child = Child.start(config, classpathWithoutBinding, 0)) {
            int code = child.awaitExit(CHILD_TIMEOUT_MS);
            String output = child.dump();
            assertEquals("没有日志绑定属于启动失败（1），不是用法错误，实际输出：\n" + output, 1, code);
            assertTrue("必须明确说「没有 slf4j 绑定」并给处置办法，实际输出：\n" + output,
                    output.contains("没有 slf4j 绑定"));
        }
    }

    /**
     * <b>真进程：起 → 发布 → 对外可查 → 到点自己关</b>。
     *
     * <p>这条用例把「组合根在用例里能装配」升级成「进程能按配置跑起来」：
     * 规则从 {@code warzone_rule} 读、目录从测试库读、发布进 {@code platform_warzone}、
     * 查询走真实 gRPC 端口。{@code --seconds} 到点后必须自己退出（退出码 0）并打出 STOPPED 行。
     */
    @Test
    public void processShouldPublishServeAndStopOnItsOwn() throws Exception {
        Properties db = TestDatabases.properties();
        TestDatabases.ensureFixtureSchema();
        databaseTouched = true;
        DataSource warzone = TestDatabases.platform();
        DataSource fixture = TestDatabases.fixtureSchema();
        seedRules(warzone);
        seedDirectory(fixture);
        int port = freePort();

        Properties properties = completeProperties(db.getProperty("url"), db.getProperty("user"),
                db.getProperty("password", ""), db.getProperty("driver", "com.mysql.cj.jdbc.Driver"));
        properties.setProperty(PublishProcessConfig.KEY_GRPC_PORT, Integer.toString(port));
        properties.setProperty(PublishProcessConfig.KEY_TICK_INTERVAL_MS, "200");
        Path config = writeConfig(toText(properties));

        try (Child child = Child.start(config, String.join(java.io.File.pathSeparator, classpath()), 8)) {
            String ready = child.awaitLine(WarZonePublishProcess.READY_PREFIX, CHILD_TIMEOUT_MS);
            assertTrue("READY 行必须带上实际监听端口（写 0 时只有它能回答），实际：" + ready,
                    ready.contains("grpcPort=" + port));
            assertTrue("READY 行要带 purpose（多进程部署时靠它区分），实际：" + ready,
                    ready.contains("purpose=" + purpose));

            try (WarZoneQueryClient client = WarZoneQueryClient.connect("127.0.0.1", port, 5_000L)) {
                WarZoneQueryClient.SnapshotReply latest = awaitPublished(client);
                assertTrue("对外必须能查到刚发布的版本，实际：" + latest.status() + " / " + latest.message(),
                        latest.ok());
                assertNotNull("status=OK 时必须带快照", latest.snapshot());
                assertEquals("显式名单给的是 1|2 一组", List.of(1, 2),
                        WarZoneQueryClient.members(latest.snapshot()));
                assertTrue("跨进程传输后摘要必须还能对上", latest.snapshot().digestMatches());
            }

            String stopped = child.awaitLine(WarZonePublishProcess.STOPPED_PREFIX, CHILD_TIMEOUT_MS);
            assertTrue("STOPPED 行要带成功轮数，实际：" + stopped, stopped.contains("tickCount="));
            assertTrue("必须至少跑过一轮（否则这条用例没验证到调度）", tickCount(stopped) >= 1);
            assertTrue("不该有失败的轮次，实际：" + stopped, stopped.contains("failedTickCount=0"));

            int code = child.awaitExit(CHILD_TIMEOUT_MS);
            assertEquals("--seconds 到点后必须自己退出且退出码为 0，实际输出：\n" + child.dump(), 0, code);
        }
    }

    /**
     * <b>人工发布（{@code --manual-publish}）</b>：写入 → 幂等 → 同期重发被拒 → {@code --force} 放行。
     *
     * <p>这条用例钉四件事，任何一件坏了都只能在线上发现：
     * <ol>
     *   <li>操作来源真的落库（审计的第一判据）；</li>
     *   <li>重复执行同一条命令是<b>幂等</b>，不是产生第二个版本；</li>
     *   <li>目录内容变了之后，同期重发<b>不带 --force 必须冲突</b>（否则「内容修正」与「手滑」分不开）；</li>
     *   <li>带 {@code --force} 才允许替换已发布内容，并产生新版本。</li>
     * </ol>
     *
     * <p><b>为什么发的是「下一期」而不是「当前期」</b>：测试库的目录快照是<b>此刻</b>才创建的，
     * 而当前周期的计算基准（周期起点）早于它 —— {@code WarZonePartitionCalculator} 会以
     * {@code BASIS_TIME_INVALID} 拒绝（「不能拿此刻才读到的目录去回算一个已经开始的周期」）。
     * 这条规则对自动调度与人工发布是同一个，所以这里用 {@code --from-ms=<下一期起点>}。
     * 「要不要允许人工补发当前期」是待拍板的设计问题，见交接文件 §0.5.1。
     */
    @Test
    public void manualPublishShouldWriteWithOperatorAndBeIdempotent() throws Exception {
        Properties db = TestDatabases.properties();
        TestDatabases.ensureFixtureSchema();
        databaseTouched = true;
        DataSource warzone = TestDatabases.platform();
        DataSource fixture = TestDatabases.fixtureSchema();
        seedRules(warzone);
        seedDirectory(fixture);

        // 下一期的起点：basisMs 在目录快照创建时间之后，绕开 BASIS_TIME_INVALID（见 javadoc）。
        PublicationSchedule schedule = new PublicationSchedule(purpose, ZoneOffset.UTC, 1, 3 * DAY, DAY);
        long nextFromMs = schedule.nextAfter(System.currentTimeMillis()).effectiveFromMs();
        String fromArg = "--from-ms=" + nextFromMs;

        Properties properties = completeProperties(db.getProperty("url"), db.getProperty("user"),
                db.getProperty("password", ""), db.getProperty("driver", "com.mysql.cj.jdbc.Driver"));
        Path config = writeConfig(toText(properties));

        Result first = runInProcess("--config=" + config, "--manual-publish", "--operator=gm-001", fromArg);
        assertEquals("人工发布必须成功，实际 stdout：" + first.out() + " / stderr：" + first.err(),
                0, first.code());
        assertTrue("要有 MANUAL_PUBLISHED 行，实际：" + first.out(), first.out().contains("MANUAL_PUBLISHED"));
        assertTrue("行里要带 operator（审计），实际：" + first.out(), first.out().contains("operator=gm-001"));
        assertEquals("操作来源要落库（发布记录要能回答「是谁改的」）", "gm-001", lastOperator(warzone));
        long firstVersion = maxVersion(warzone);
        assertEquals("第一次必须是 v1", 1L, firstVersion);

        Result second = runInProcess("--config=" + config, "--manual-publish", "--operator=gm-001", fromArg);
        assertEquals("重复执行同一条命令不是失败", 0, second.code());
        assertTrue("内容没变 → 幂等命中，实际：" + second.out(), second.out().contains("MANUAL_IDEMPOTENT"));
        assertEquals("幂等命中不能产生新版本", firstVersion, maxVersion(warzone));

        // 改目录内容（加一个停用的服 → 内容哈希变 → 摘要变），同期重发就不该再是幂等。
        new Jdbc(fixture).update("INSERT INTO ZoneConfig(ZoneId, Name, ZoneResourceId, OpenDateTime, IsUsing, "
                + "RunStartDateTime, RunEndDateTime) VALUES(?, ?, ?, NOW() - INTERVAL 30 DAY, 0, NULL, NULL)",
                Integer.valueOf(3), "zone3", Integer.valueOf(1));

        Result conflict = runInProcess("--config=" + config, "--manual-publish", "--operator=gm-001", fromArg);
        assertEquals("同期重发没有声明强改必须冲突（退出码 3），实际 stdout：" + conflict.out()
                        + " / stderr：" + conflict.err(),
                3, conflict.code());
        assertTrue(conflict.out().contains("MANUAL_CONFLICT"));

        // FORCE 允许「同期重发」，但存储仍要求新版本的生效起点**晚于**上一版 ——
        // 否则 snapshotFor(同一时刻) 会有两个答案。所以强改这一跑把起点推到期内 1 小时。
        Result forced = runInProcess("--config=" + config, "--manual-publish", "--operator=gm-001",
                "--from-ms=" + (nextFromMs + 3_600_000L), "--force");
        assertEquals("显式 --force 才允许替换已发布内容，实际 stdout：" + forced.out() + " / stderr："
                + forced.err(), 0, forced.code());
        assertTrue(forced.out().contains("MANUAL_PUBLISHED"));
        assertEquals("强改必须产生新版本", firstVersion + 1, maxVersion(warzone));
    }

    // ------------------------------------------------------------------ 测试样例

    /** 规则按周期登记：进程每一轮 tick 会看「当前」与「下一个」两个周期，两个都要有规则。 */
    private void seedRules(DataSource warzone) {
        Jdbc jdbc = new Jdbc(warzone);
        PublicationSchedule schedule = new PublicationSchedule(purpose, ZoneOffset.UTC, 1, 3 * DAY, DAY);
        long now = System.currentTimeMillis();
        for (String periodKey : List.of(schedule.windowFor(now).periodKey(),
                schedule.nextAfter(now).periodKey())) {
            jdbc.update("INSERT INTO warzone_rule(Purpose, PeriodKey, RuleType, RuleVersion, GroupSize, "
                            + "MinOpenDays, RemainderPolicy, IncludedStatuses, Note, UpdatedBy, UpdatedAtMs) "
                            + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    purpose, periodKey, JdbcWarZoneRuleSource.TYPE_EXPLICIT, Long.valueOf(1L), null, null, null,
                    null, null, "test", Long.valueOf(1_700_000_000_000L));
            jdbc.update("INSERT INTO warzone_rule_group(Purpose, PeriodKey, GroupIndex, Position, ZoneId) "
                    + "VALUES(?, ?, ?, ?, ?)", purpose, periodKey, Integer.valueOf(0), Integer.valueOf(0),
                    Integer.valueOf(1));
            jdbc.update("INSERT INTO warzone_rule_group(Purpose, PeriodKey, GroupIndex, Position, ZoneId) "
                    + "VALUES(?, ?, ?, ?, ?)", purpose, periodKey, Integer.valueOf(0), Integer.valueOf(1),
                    Integer.valueOf(2));
        }
    }

    /** 测试库只放两个 OPEN 服，且同属一个合服单元（显式名单要求覆盖全部 OPEN 服）。 */
    private static void seedDirectory(DataSource fixture) {
        Jdbc jdbc = new Jdbc(fixture);
        jdbc.update("DELETE FROM ZoneConfig");
        jdbc.update("DELETE FROM ZoneResource");
        jdbc.update("INSERT INTO ZoneResource(ZoneResourceId, ZoneDbName) VALUES(?, ?)",
                Integer.valueOf(1), "db_zone_1");
        for (int zoneId : new int[] {1, 2}) {
            jdbc.update("INSERT INTO ZoneConfig(ZoneId, Name, ZoneResourceId, OpenDateTime, IsUsing, "
                            + "RunStartDateTime, RunEndDateTime) VALUES(?, ?, ?, NOW() - INTERVAL 30 DAY, 1, "
                            + "NULL, NULL)",
                    Integer.valueOf(zoneId), "区服" + zoneId, Integer.valueOf(1));
        }
    }

    /** 轮询 gRPC：首轮 tick 是异步的，READY 行出现时版本可能还没写进去。 */
    private WarZoneQueryClient.SnapshotReply awaitPublished(WarZoneQueryClient client) throws Exception {
        long deadline = System.currentTimeMillis() + CHILD_TIMEOUT_MS;
        WarZoneQueryClient.SnapshotReply latest = null;
        while (System.currentTimeMillis() < deadline) {
            latest = client.latest(purpose);
            if (latest.ok()) {
                return latest;
            }
            Thread.sleep(50L);
        }
        throw new AssertionError("等不到发布结果（" + CHILD_TIMEOUT_MS + "ms），最后一次：" + latest.status()
                + " / " + latest.message());
    }

    private static long tickCount(String stoppedLine) {
        int start = stoppedLine.indexOf("tickCount=");
        assertTrue("STOPPED 行里没有 tickCount，实际：" + stoppedLine, start >= 0);
        int from = start + "tickCount=".length();
        int end = stoppedLine.indexOf(' ', from);
        String value = end < 0 ? stoppedLine.substring(from) : stoppedLine.substring(from, end);
        return Long.parseLong(value);
    }

    /** 当前用途已分配的最大版本号；一条都没有时 0。 */
    private long maxVersion(DataSource warzone) throws SQLException {
        try (Connection connection = warzone.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COALESCE(MAX(SnapshotVersion), 0) FROM warzone_publication WHERE Purpose = ?")) {
            statement.setString(1, purpose);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        }
    }

    /** 最新一条发布记录的 Operator（审计判据）。 */
    private String lastOperator(DataSource warzone) throws SQLException {
        try (Connection connection = warzone.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT Operator FROM warzone_publication WHERE Purpose = ? "
                             + "ORDER BY SnapshotVersion DESC LIMIT 1")) {
            statement.setString(1, purpose);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getString(1) : null;
            }
        }
    }

    private Properties completeProperties(String warzoneUrl, String user, String password, String driver) {
        Properties properties = new Properties();
        properties.setProperty(PublishProcessConfig.KEY_PURPOSE, purpose);
        properties.setProperty(PublishProcessConfig.KEY_ZONE, "UTC");
        properties.setProperty(PublishProcessConfig.KEY_PERIOD_DAYS, "1");
        properties.setProperty(PublishProcessConfig.KEY_LEAD_TIME_MS, Long.toString(3 * DAY));
        properties.setProperty(PublishProcessConfig.KEY_PREPARE_BY_MS, Long.toString(DAY));
        properties.setProperty(PublishProcessConfig.KEY_URL, warzoneUrl);
        properties.setProperty(PublishProcessConfig.KEY_USER, user);
        properties.setProperty(PublishProcessConfig.KEY_PASSWORD, password);
        properties.setProperty(PublishProcessConfig.KEY_DRIVER, driver);
        properties.setProperty(PublishProcessConfig.KEY_DIRECTORY_URL,
                TestDatabases.withDatabase(warzoneUrl, TestDatabases.FIXTURE_DATABASE));
        return properties;
    }

    private Path writeConfig(String content) throws IOException {
        Path file = Files.createTempFile("warzone-publish-", ".properties");
        // 刻意带一行中文注释：进程按 UTF-8 读配置，按 ISO-8859-1 读会让它变乱码（值不受影响，所以很难发现）。
        Files.writeString(file, "# 发布进程配置（用例生成）\n" + content, StandardCharsets.UTF_8);
        tempFiles.add(file);
        return file;
    }

    /** 把 Properties 写成配置文本；反斜杠要转义（Properties 把 {@code \} 当转义符）。 */
    private static String toText(Properties properties) {
        StringBuilder text = new StringBuilder();
        for (String key : new TreeSet<>(properties.stringPropertyNames())) {
            text.append(key).append('=').append(properties.getProperty(key).replace("\\", "\\\\"))
                    .append('\n');
        }
        return text.toString();
    }

    private static Result runInProcess(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            int code = WarZonePublishProcess.run(args, outStream, errStream);
            return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        }
    }

    private record Result(int code, String out, String err) {
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /**
     * 子进程的 classpath。
     *
     * <p>surefire 3.x 把完整测试 classpath 放进 {@code surefire.test.class.path}；直接读
     * {@code java.class.path} 会拿到 surefire 自己的 booter jar。两条都读不到时直接失败 ——
     * 静默用空 classpath 会让子进程报「找不到主类」，看起来像代码问题。
     */
    private static List<String> classpath() {
        String classpath = System.getProperty("surefire.test.class.path");
        if (classpath == null || classpath.isBlank()) {
            classpath = System.getProperty("java.class.path");
        }
        assertTrue("拿不到子进程 classpath（surefire.test.class.path 与 java.class.path 都为空）",
                classpath != null && !classpath.isBlank());
        return List.of(classpath.split(java.io.File.pathSeparator));
    }

    /** 一个子 JVM：收集全部输出（stderr 合并进来），按前缀等某一行。 */
    private static final class Child implements AutoCloseable {

        private final Process process;

        private final List<String> lines = Collections.synchronizedList(new ArrayList<>());

        private Child(Process process) {
            this.process = process;
            Thread pump = new Thread(() -> {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        lines.add(line);
                    }
                } catch (IOException e) {
                    lines.add("PUMP_FAILED " + e.getClass().getSimpleName() + " - " + e.getMessage());
                }
            }, "publish-process-output");
            pump.setDaemon(true);
            pump.start();
        }

        private static Child start(Path config, String classpath, int seconds) throws IOException {
            List<String> command = new ArrayList<>();
            command.add(javaBinary());
            command.add("-Dstdout.encoding=UTF-8");
            command.add("-Dstderr.encoding=UTF-8");
            command.add("-Dfile.encoding=UTF-8");
            command.add("-cp");
            command.add(classpath);
            command.add(WarZonePublishProcess.class.getName());
            command.add("--config=" + config.toAbsolutePath());
            if (seconds > 0) {
                command.add("--seconds=" + seconds);
            }
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            return new Child(builder.start());
        }

        private String awaitLine(String prefix, long timeoutMs) throws InterruptedException {
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < deadline) {
                synchronized (lines) {
                    for (String line : lines) {
                        if (line.startsWith(prefix)) {
                            return line;
                        }
                    }
                }
                if (!process.isAlive()) {
                    fail("子进程在输出 " + prefix + " 之前就退出了（退出码 " + process.exitValue()
                            + "）。全部输出：\n" + dump());
                }
                Thread.sleep(20L);
            }
            fail("等 " + prefix + " 超时（" + timeoutMs + "ms）。全部输出：\n" + dump());
            return null;
        }

        private int awaitExit(long timeoutMs) throws InterruptedException {
            assertTrue("子进程应在 " + timeoutMs + "ms 内退出，实际输出：\n" + dump(),
                    process.waitFor(timeoutMs, TimeUnit.MILLISECONDS));
            return process.exitValue();
        }

        private String dump() {
            synchronized (lines) {
                return String.join("\n", lines);
            }
        }

        @Override
        public void close() {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            try {
                process.waitFor(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private static String javaBinary() {
            Path java = Paths.get(System.getProperty("java.home"), "bin",
                    System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java");
            assertTrue("找不到 java 可执行文件：" + java, Files.isExecutable(java));
            return java.toString();
        }
    }
}
