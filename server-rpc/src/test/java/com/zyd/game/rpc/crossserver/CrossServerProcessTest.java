package com.zyd.game.rpc.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.After;
import org.junit.Test;

import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.crossserver.CrossServerClient.Reply;
import com.zyd.game.rpc.crossserver.CrossServerClient.Status;

/**
 * 跨服进程入口：<b>用法错误</b> + 一次「起 → 服务 → 到点自己关」。
 *
 * <p><b>为什么这条端到端在进程内跑</b>：要验证的是「配置 → 钉版本 → 起 gRPC → 处理器 → 关」这条装配链，
 * 而 {@link CrossServerProcess#run} 已经是可测的运行体（不调 {@code System.exit}）。
 * 进程级的退出码与 shutdown hook 在发布进程那里已经用真子进程钉过
 * （{@code WarZonePublishProcessTest}），这里不重复那一层的代价。
 *
 * <p><b>发布服务用真 loopback</b>（{@link CrossServerTestFixtures}）：钉版本这一步必须真发 RPC，
 * 否则「版本不存在时拒绝启动」这条根本测不到。
 */
public class CrossServerProcessTest {

    private static final long WAIT_MS = 20_000L;

    /** 用例自己登记的操作名（进程启动前登记，用来证明它真的读了登记表）。 */
    private static final String REGISTERED_OP = "test.cross.echo";

    private RpcServer queryServer;

    @After
    public void stopQueryServer() {
        if (queryServer != null) {
            queryServer.close();
        }
        CrossServerOperations.unseal();
        CrossServerOperations.unregister(REGISTERED_OP);
    }

    @Test
    public void helpShouldExitZeroAndPrintTheKeyTable() {
        Result result = runInProcess("--help");

        assertEquals(0, result.code());
        assertTrue("用法里必须给出 --config", result.out().contains("--config="));
        assertTrue("用法里必须说明 --seconds 的语义", result.out().contains("--seconds="));
        assertEquals("--help 不该往 stderr 写东西，实际：" + result.err(), "", result.err());
    }

    @Test
    public void missingConfigShouldExitTwo() {
        Result result = runInProcess();

        assertEquals(2, result.code());
        assertTrue(result.err().contains("--config"));
    }

    @Test
    public void unknownArgumentShouldExitTwo() {
        Result result = runInProcess("--config=x.properties", "--port=9600");

        assertEquals(2, result.code());
        assertTrue(result.err().contains("--port=9600"));
    }

    @Test
    public void missingFileShouldExitTwo() {
        Path missing = Path.of(System.getProperty("java.io.tmpdir"),
                "no-such-crossserver-" + System.nanoTime() + ".properties");

        Result result = runInProcess("--config=" + missing);

        assertEquals(2, result.code());
        assertTrue(result.err().contains(missing.toAbsolutePath().normalize().toString()));
    }

    @Test
    public void invalidConfigShouldExitTwoAndNameTheKeys() throws IOException {
        Path config = writeConfig("purpose=ranking\n");

        Result result = runInProcess("--config=" + config);

        assertEquals(2, result.code());
        assertTrue("缺键要一次报全，实际：" + result.err(), result.err().contains("publishHost"));
        assertTrue("要指名 pinnedVersion，实际：" + result.err(), result.err().contains("pinnedVersion"));
    }

    /**
     * <b>起 → 处理一条请求 → 到点自己关</b>。
     *
     * <p>请求走内置诊断操作 {@value CrossServerProcess#OPERATION_INFO}：它不依赖任何业务处理器，
     * 但走的是完整链路（版本校验 → 路由 → 处理器 → 响应）。
     */
    @Test
    public void shouldServeRequestsAndStopOnItsOwn() throws Exception {
        long now = System.currentTimeMillis();
        WarZoneSnapshot snapshot = CrossServerTestFixtures.snapshot(now);
        queryServer = CrossServerTestFixtures.startQueryServer(snapshot);

        Path config = writeConfig("purpose=" + CrossServerTestFixtures.PURPOSE + "\n"
                + "publishHost=127.0.0.1\n"
                + "publishPort=" + queryServer.port() + "\n"
                + "pinnedVersion=1\n"
                + "listenPort=0\n"
                + "deadlineMs=2000\n");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        AtomicInteger exitCode = new AtomicInteger(Integer.MIN_VALUE);
        try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            Thread process = new Thread(() -> exitCode.set(
                    CrossServerProcess.run(new String[] {"--config=" + config, "--seconds=2"}, outStream,
                            errStream)), "crossserver-under-test");
            process.start();

            String ready = awaitLine(out, CrossServerProcess.READY_PREFIX);
            assertTrue("READY 行要带实际监听端口与钉死的版本，实际：" + ready,
                    ready.contains("pinnedVersion=1") && ready.contains("periodKey="
                            + CrossServerTestFixtures.PERIOD));
            int port = listenPort(ready);

            try (CrossServerClient client = CrossServerClient.connect("127.0.0.1", port, 3_000L)) {
                Reply reply = client.call(CrossServerTestFixtures.PURPOSE, 1L, 1,
                        CrossServerProcess.OPERATION_INFO);
                assertEquals("内置诊断操作必须成功，实际：" + reply.message(), Status.OK, reply.status());
                assertEquals(0, reply.groupIndex());
                String text = new String(reply.payload(), StandardCharsets.UTF_8);
                assertTrue("诊断负载要能读出路由结果，实际：" + text,
                        text.contains("zone=1") && text.contains("group=0"));
            }

            process.join(TimeUnit.SECONDS.toMillis(15));
            assertTrue("--seconds 到点后必须自己退出，实际 stdout：" + outText(out) + " / stderr：" + outText(err),
                    !process.isAlive());
        }

        assertEquals("正常关闭退出码为 0", 0, exitCode.get());
        assertTrue("要打出 STOPPED 行", outText(out).contains(CrossServerProcess.STOPPED_PREFIX));
    }

    /**
     * <b>进程启动前登记的操作，启动后必须真的能被调通</b>（2026-11-10 加的登记处）。
     *
     * <p>只测 {@link CrossServerOperations} 本身证明不了「进程读了它」—— 这条走完整链路：
     * 登记 → 起进程 → READY 行列出该操作 → 客户端调用 → 处理器回包。
     */
    @Test
    public void shouldServeAnOperationRegisteredBeforeStart() throws Exception {
        byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);
        CrossServerOperations.register(REGISTERED_OP, call -> call.payload());

        long now = System.currentTimeMillis();
        WarZoneSnapshot snapshot = CrossServerTestFixtures.snapshot(now);
        queryServer = CrossServerTestFixtures.startQueryServer(snapshot);
        Path config = writeConfig("purpose=" + CrossServerTestFixtures.PURPOSE + "\n"
                + "publishHost=127.0.0.1\n"
                + "publishPort=" + queryServer.port() + "\n"
                + "pinnedVersion=1\n"
                + "listenPort=0\n"
                + "deadlineMs=2000\n");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        AtomicInteger exitCode = new AtomicInteger(Integer.MIN_VALUE);
        try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            Thread process = new Thread(() -> exitCode.set(
                    CrossServerProcess.run(new String[] {"--config=" + config, "--seconds=2"}, outStream,
                            errStream)), "crossserver-under-test");
            process.start();

            String ready = awaitLine(out, CrossServerProcess.READY_PREFIX);
            assertTrue("READY 行要列出实际生效的操作（证明进程读的是登记表，不是写死的），实际：" + ready,
                    ready.contains(REGISTERED_OP));
            int port = listenPort(ready);

            try (CrossServerClient client = CrossServerClient.connect("127.0.0.1", port, 3_000L)) {
                Reply reply = client.call(CrossServerTestFixtures.PURPOSE, 1L, 1, REGISTERED_OP, payload);
                assertEquals("登记的操作必须能调通，实际：" + reply.message(), Status.OK, reply.status());
                org.junit.Assert.assertArrayEquals("负载必须原样带回", payload, reply.payload());
            }

            process.join(TimeUnit.SECONDS.toMillis(15));
            assertTrue("--seconds 到点后必须自己退出", !process.isAlive());
        }
        assertEquals(0, exitCode.get());
        assertTrue("关闭之后必须解封（允许重启后重新登记）", !CrossServerOperations.sealed());
    }

    // ------------------------------------------------------------------ 测试样例

    private static Result runInProcess(String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        try (PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);
             PrintStream errStream = new PrintStream(err, true, StandardCharsets.UTF_8)) {
            int code = CrossServerProcess.run(args, outStream, errStream);
            return new Result(code, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
        }
    }

    private static Path writeConfig(String content) throws IOException {
        Path file = Files.createTempFile("crossserver-", ".properties");
        // 刻意带一行中文注释：进程按 UTF-8 读配置，按 ISO-8859-1 读会让它变乱码（值不受影响，很难发现）。
        Files.writeString(file, "# 跨服进程配置（用例生成）\n" + content, StandardCharsets.UTF_8);
        file.toFile().deleteOnExit();
        return file;
    }

    private static String awaitLine(ByteArrayOutputStream out, String prefix) throws InterruptedException {
        long deadline = System.currentTimeMillis() + WAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            for (String line : outText(out).split("\\R")) {
                if (line.startsWith(prefix)) {
                    return line;
                }
            }
            Thread.sleep(20L);
        }
        fail("等 " + prefix + " 超时（" + WAIT_MS + "ms），实际输出：\n" + outText(out));
        return null;
    }

    private static int listenPort(String readyLine) {
        Matcher matcher = Pattern.compile("listenPort=(\\d+)").matcher(readyLine);
        if (!matcher.find()) {
            fail("READY 行里没有 listenPort：" + readyLine);
        }
        return Integer.parseInt(matcher.group(1));
    }

    private static String outText(ByteArrayOutputStream out) {
        return out.toString(StandardCharsets.UTF_8);
    }

    private record Result(int code, String out, String err) {
    }
}
