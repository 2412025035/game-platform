package com.zyd.game.rpc.warzone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

/**
 * <b>双 JVM 回归</b>：服务端、发布端、读端分别在<b>独立进程</b>里（真实端口 + 各自类加载器）。
 *
 * <p><b>为什么同进程 loopback 不够</b>：同一个 JVM 里描述符、静态状态、线程池都是共享的 ——
 * 测不到「两个进程各自解析 {@code warzone.ds}」「一侧被杀之后另一侧是 UNAVAILABLE 还是空结果」
 * 「服务端重启后客户端能不能重新同步」。这三条正是任务书 §10.7 要求 RPC03 覆盖的
 * 「断线恢复 / 重启」，而它们只在跨进程时才存在。
 *
 * <p><b>进程之间用「一行一条结论」的 stdout 协议</b>，不靠 sleep 对齐时序：
 * 断线场景里子进程会先打印 {@code WAIT_KILL} 并等父进程发一行，父进程杀完服务端再发 ——
 * 靠 sleep 的写法在负载下会飘（交接文件坑 112 的两次教训）。
 *
 * <p><b>超时给足</b>：子进程启动 + gRPC 握手 + deadline（5s）叠加，单条最长 60s。
 * 超时失败时会把子进程的全部输出打出来，否则只会看到一句「没等到」。
 */
public class WarZoneDualJvmTest {

    private static final long CHILD_TIMEOUT_MS = 60_000L;

    @Test
    public void publishInOneJvmShouldBeReadableFromAnother() throws Exception {
        int port = freePort();
        try (Child server = Child.start(port, "server")) {
            String ready = server.awaitLine("READY");
            assertEquals("预置的必须是 v1", "1", value(ready, "seedVersion="));
            String seedDigest = value(ready, "seedDigest=");

            try (Child publisher = Child.start(port, "publish")) {
                String published = publisher.awaitLine("PUBLISHED=");
                assertTrue("跨进程发布必须成功，实际：" + published, published.contains("PUBLISHED=true"));
                assertTrue("预置 v1 之后发布 v2，实际：" + published, published.contains("version=2"));
                String publishedDigest = value(published, "digest=");
                assertNotEquals("v2 的内容必须与 v1 不同，否则这条用例证明不了任何事",
                        seedDigest, publishedDigest);
                publisher.awaitExit();

                try (Child reader = Child.start(port, "read", "--version=2")) {
                    String read = reader.awaitLine("READ");
                    assertTrue("另一个进程按版本读必须成功，实际：" + read, read.contains("status=OK"));
                    assertTrue(read, read.contains("version=2"));
                    assertEquals("跨进程读回的摘要必须与发布侧一致（两端都不重算）",
                            publishedDigest, value(read, "digest="));

                    String latest = reader.awaitLine("LATEST");
                    assertTrue("latest 必须看到刚发布的未来版本，实际：" + latest, latest.contains("version=2"));
                }
            }
        }
    }

    @Test
    public void restartedServerShouldServeTheSameAuthoritativeDigest() throws Exception {
        int port = freePort();
        String beforeRestart;
        try (Child server = Child.start(port, "server")) {
            beforeRestart = value(server.awaitLine("READY"), "seedDigest=");
        }

        try (Child restarted = Child.start(port, "server")) {
            assertEquals("重启后必须给出同一份权威内容（种子是确定的）",
                    beforeRestart, value(restarted.awaitLine("READY"), "seedDigest="));

            try (Child reader = Child.start(port, "read", "--version=1")) {
                String read = reader.awaitLine("READ");
                assertTrue("重启后按版本读必须成功，实际：" + read, read.contains("status=OK"));
                assertEquals("重启后读回的摘要必须与重启前一致", beforeRestart, value(read, "digest="));
            }
        }
    }

    @Test
    public void clientShouldReportFailureNotNotPublishedWhenTheServerDies() throws Exception {
        int port = freePort();
        try (Child server = Child.start(port, "server");
             Child hold = Child.start(port, "hold")) {
            String pull1 = hold.awaitLine("PULL1=");
            assertTrue("第一次拉取必须成功，实际：" + pull1,
                    pull1.contains("PULL1=UPDATED") && pull1.contains("READY=true"));

            hold.awaitLine("WAIT_KILL");
            server.close();
            hold.send("GO");

            String pull2 = hold.awaitLine("PULL2=");
            assertTrue("连不上必须报 FAILED，而不是折成「没发布」，实际：" + pull2,
                    pull2.contains("PULL2=FAILED"));
            assertTrue("本地已加载的版本仍然可用（用旧数据 + 告警，而不是停摆），实际：" + pull2,
                    pull2.contains("READY=true"));

            String cache = hold.awaitLine("CACHE_STILL_ANSWERS=");
            assertTrue("断线后本地缓存必须还能回答已加载的版本，实际：" + cache,
                    cache.contains("CACHE_STILL_ANSWERS=true"));
        }
    }

    private static String value(String line, String key) {
        int start = line.indexOf(key);
        if (start < 0) {
            fail("输出里没有 " + key + "：" + line);
        }
        int from = start + key.length();
        int end = line.indexOf(' ', from);
        return end < 0 ? line.substring(from) : line.substring(from, end);
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** 一个子 JVM：收集全部输出（stderr 合并进来），按前缀等某一行。 */
    private static final class Child implements AutoCloseable {

        private final Process process;
        private final List<String> lines = Collections.synchronizedList(new ArrayList<>());
        private final Writer stdin;

        private Child(Process process) {
            this.process = process;
            this.stdin = new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8);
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
            }, "probe-output");
            pump.setDaemon(true);
            pump.start();
        }

        private static Child start(int port, String role, String... extra) throws IOException {
            List<String> command = new ArrayList<>();
            command.add(javaBinary());
            command.add("-Dstdout.encoding=UTF-8");
            command.add("-Dstderr.encoding=UTF-8");
            command.add("-Dfile.encoding=UTF-8");
            command.add("-cp");
            command.add(classpath());
            command.add(WarZoneDualJvmProbe.class.getName());
            command.add("--role=" + role);
            command.add("--port=" + port);
            Collections.addAll(command, extra);
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            return new Child(builder.start());
        }

        /** 等到以 {@code prefix} 开头的行；超时或子进程提前退出时带着全部输出失败。 */
        private String awaitLine(String prefix) throws InterruptedException {
            long deadline = System.currentTimeMillis() + CHILD_TIMEOUT_MS;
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
            fail("等 " + prefix + " 超时（" + CHILD_TIMEOUT_MS + "ms）。全部输出：\n" + dump());
            return null;
        }

        private void send(String line) throws IOException {
            stdin.write(line);
            stdin.write('\n');
            stdin.flush();
        }

        private void awaitExit() throws InterruptedException {
            assertTrue("子进程应在 " + CHILD_TIMEOUT_MS + "ms 内退出，实际输出：\n" + dump(),
                    process.waitFor(CHILD_TIMEOUT_MS, TimeUnit.MILLISECONDS));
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

        /**
         * 子进程的 classpath。
         *
         * <p>surefire 3.x 把完整测试 classpath 放进 {@code surefire.test.class.path}；
         * 直接读 {@code java.class.path} 会拿到 surefire 自己的 booter jar（manifest 里虽然有
         * Class-Path，但那是相对路径，换工作目录就断）。两条都读不到时直接失败 ——
         * 静默用空 classpath 会让子进程报「找不到主类」，看起来像代码问题。
         */
        private static String classpath() {
            String classpath = System.getProperty("surefire.test.class.path");
            if (classpath == null || classpath.isBlank()) {
                classpath = System.getProperty("java.class.path");
            }
            assertTrue("拿不到子进程 classpath（surefire.test.class.path 与 java.class.path 都为空）",
                    classpath != null && !classpath.isBlank());
            return classpath;
        }
    }
}
