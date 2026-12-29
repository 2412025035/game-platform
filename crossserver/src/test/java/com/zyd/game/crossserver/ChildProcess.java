package com.zyd.game.crossserver;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 一个真实的子进程（跨服宿主 / 控制面），供多进程用例使用。
 *
 * <p><b>为什么要有它</b>：{@code ActorManager} 是进程级单例、模块名就是 purpose，
 * 因此同一个 JVM 里起不了两台同 purpose 的宿主（实测第二台在关闭时撞
 * 「actor module not registered」）。「一台机器多个进程 / 多台机器各一个进程」是这套架构的
 * 核心部署形态，只有真的起进程才能验证 —— 顺带把这三段也覆盖了：配置文件解析、
 * {@code ServiceLoader} 找到玩法模块、{@code READY} 协议行报出真实端口。
 *
 * <p><b>为什么等 {@code READY} 行而不是等端口连通</b>：跨服宿主是「先绑端口、再注册、再装载」
 * （{@code listenPort=0} 时绑完才知道端口），所以「端口能连上」不等于「已经注册并装载」。
 * {@code READY} 是框架给脚本的<b>协议行</b>，它的出现才代表启动完成
 * （这也是仓库允许直写 stdout 的三类例外之一）。
 *
 * <p><b>失败可见</b>：进程提前退出时抛出的消息里带<b>全部输出</b>，否则唯一的现象是
 * 「等 N 秒没等到 READY」，而真正的原因（配置错 / 没有玩法模块 / 连不上库）被埋在子进程的 stderr 里。
 *
 * <p><b>长 classpath 走 argfile</b>：命令行 32K 上限，{@code java @file} 是唯一稳妥写法。
 * <b>并发</b>：输出收集用 {@link CopyOnWriteArrayList}，读线程只追加。
 */
final class ChildProcess implements AutoCloseable {

    /** 跨服宿主的就绪行（与 {@link CrossServerHost#READY_PREFIX} 同值）。 */
    static final String CROSS_SERVER_READY = "[CrossServerHost] READY ";

    /** 控制面（发布进程）的就绪行；{@code WarZonePublishProcess.READY_PREFIX} 是包内可见，这里写字面量。 */
    static final String CONTROL_PLANE_READY = "[WarZonePublish] READY ";

    private final Process process;

    private final List<String> output = new CopyOnWriteArrayList<>();

    private ChildProcess(Process process) {
        this.process = process;
        Thread reader = new Thread(this::drain, "child-" + process.pid());
        reader.setDaemon(true);
        reader.start();
    }

    /**
     * 启动子进程并等它打出就绪行。
     *
     * @param argFile      {@code java @argfile} 的路径
     * @param readyPrefix  就绪行前缀（{@link #CROSS_SERVER_READY} / {@link #CONTROL_PLANE_READY}）
     */
    static ChildProcess start(Path argFile, String readyPrefix, long timeoutMs) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(javaExecutable(), "@" + argFile.toAbsolutePath());
        builder.redirectErrorStream(true);
        ChildProcess child = new ChildProcess(builder.start());
        child.awaitLine(readyPrefix, timeoutMs);
        return child;
    }

    /**
     * 等某一行出现。
     *
     * @return 这一行（调用方自己解析字段）
     */
    String awaitLine(String prefix, long timeoutMs) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            for (String line : output) {
                if (line.startsWith(prefix)) {
                    return line;
                }
            }
            if (!process.isAlive()) {
                throw new IllegalStateException("子进程在出现「" + prefix + "」之前退出了（退出码 "
                        + process.exitValue() + "）。全部输出：\n" + allOutput());
            }
            Thread.sleep(50L);
        }
        throw new IllegalStateException("等 " + timeoutMs + "ms 仍没等到「" + prefix + "」。全部输出：\n"
                + allOutput());
    }

    /**
     * 等某一行满足断言（不限于前缀；返回值就是那一行）。
     *
     * <p>游戏服探针的协议行里同一前缀（{@code FRAME} / {@code REPLY}）有很多种，按关键字挑更直接。
     */
    String awaitMatching(String what, Predicate<String> matcher, long timeoutMs) throws Exception {
        return awaitMatchingAfter(0, what, matcher, timeoutMs);
    }

    /**
     * 等「从头扫描仍在，或从 {@code fromIndex} 之后新出现」的匹配行。
     *
     * <p>{@code fromIndex} 由 {@link #lineCount()} 在发命令前取：用它把「发命令后的新帧」与
     * 「之前已经收到的同类帧」分开（例如重连后的新 {@code 2_100}）。
     */
    String awaitMatchingAfter(int fromIndex, String what, Predicate<String> matcher, long timeoutMs)
            throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            List<String> snapshot = lines();
            for (int i = Math.max(0, fromIndex); i < snapshot.size(); i++) {
                if (matcher.test(snapshot.get(i))) {
                    return snapshot.get(i);
                }
            }
            if (!process.isAlive()) {
                throw new IllegalStateException("子进程在等到「" + what + "」之前退出了（退出码 "
                        + process.exitValue() + "）。全部输出：\n" + allOutput());
            }
            Thread.sleep(50L);
        }
        throw new IllegalStateException("等 " + timeoutMs + "ms 仍没等到「" + what + "」。全部输出：\n"
                + allOutput());
    }

    /** 当前输出行数（用来划定「之后新出现」的起点）。 */
    int lineCount() {
        return output.size();
    }

    /** 向子进程 stdin 写一行（探针的 stdin 命令通道）。 */
    void send(String line) throws IOException {
        OutputStream stdin = process.getOutputStream();
        stdin.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        stdin.flush();
    }

    /** 从就绪行里取一个整数域（例如 {@code listenPort=} / {@code grpcPort=} / {@code shards=}）。 */
    int intField(String line, String field) {
        Matcher matcher = Pattern.compile(Pattern.quote(field) + "(\\d+)").matcher(line);
        if (!matcher.find()) {
            throw new IllegalStateException("就绪行里没有「" + field + "」：「" + line + "」");
        }
        return Integer.parseInt(matcher.group(1));
    }

    String allOutput() {
        return String.join("\n", output);
    }

    /** 子进程是否打出了某个片段（用来断言「装载了哪一组」）。 */
    boolean outputContains(String fragment) {
        return allOutput().contains(fragment);
    }

    /** 子进程是否还活着（用例失败时用来区分「它卡住了」与「它已经退出了」）。 */
    boolean isAlive() {
        return process.isAlive();
    }

    /**
     * 强杀（模拟进程崩溃 / 机器断电）。
     *
     * <p><b>为什么不用 {@link #close()}</b>：{@code close()} 走 {@code destroy()}，
     * JVM 会跑关闭钩子 —— 宿主会刷库、打出 {@code STOPPED} 行，那是<b>优雅停机</b>。
     * 自动接管用例要验的是「进程没了、什么都没来得及做，租约只能靠超时失效」，
     * 所以必须 {@code destroyForcibly()}（Windows 上是 {@code TerminateProcess}，没有钩子可跑）。
     */
    void kill() {
        process.destroyForcibly();
        try {
            process.waitFor(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 子进程 pid（多进程用例据此断言「确实不是同一个 JVM」）。 */
    long pid() {
        return process.pid();
    }

    /** 当前已收到的输出行快照（轮询解析用：比反复 allOutput() 拼整段便宜）。 */
    List<String> lines() {
        return List.copyOf(output);
    }

    private static String javaExecutable() {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        return Files.isExecutable(java) ? java.toString() : "java";
    }

    /**
     * 写一个 {@code java @argfile}。
     *
     * <p>classpath 用正斜杠：argfile 里反斜杠是转义符，Windows 路径直接写会被吃掉。
     */
    static Path writeArgFile(Path file, String purpose, String mainClass, List<String> args) throws IOException {
        return writeArgFileWithExtra(file, purpose, List.of(), mainClass, args);
    }

    /**
     * 同上，并允许追加额外的 {@code -D}（例如用例要给子进程的玩法传参数）。
     *
     * <p>额外参数必须**显式转发**：子进程是独立 JVM，父进程的 {@code -D} 不会继承。
     */
    static Path writeArgFileWithExtra(Path file, String purpose, List<String> extraJvmArgs, String mainClass,
                                      List<String> args) throws IOException {
        return writeArgFileWithClasspath(file, purpose, extraJvmArgs, List.of(), mainClass, args);
    }

    /**
     * 同上，并允许在子进程 classpath 末尾追加目录。
     *
     * <p><b>为什么需要</b>：{@code ServiceLoader} 按 classpath 上的
     * {@code META-INF/services/com.zyd.game.crossserver.CrossFeatureModule} 发现玩法，
     * 而公共测试 classpath 里那份 services 文件是所有用例共用的。要验证「一个进程托管两个 purpose」，
     * 第二个模块只能放进本用例私有的目录（见 {@code DualPurposeCrossServerTest}）：
     * 写进公共 services 会让只配了一个 purpose 的既有用例因为「多出一个模块」启动失败。
     */
    static Path writeArgFileWithClasspath(Path file, String purpose, List<String> extraJvmArgs,
                                         List<String> extraClasspath, String mainClass, List<String> args)
            throws IOException {
        List<String> lines = new java.util.ArrayList<>();
        lines.add("-Dstdout.encoding=UTF-8");
        lines.add("-Dstderr.encoding=UTF-8");
        if (purpose != null) {
            lines.add("-D" + TestFeatureModule.PURPOSE_PROPERTY + "=" + purpose);
        }
        lines.addAll(extraJvmArgs);
        String classpath = System.getProperty("java.class.path");
        for (String entry : extraClasspath) {
            classpath = classpath + java.io.File.pathSeparator + entry;
        }
        lines.add("-classpath \"" + classpath.replace('\\', '/') + "\"");
        lines.add(mainClass);
        for (String arg : args) {
            lines.add(arg.replace('\\', '/'));
        }
        Files.writeString(file, String.join("\n", lines) + "\n", StandardCharsets.UTF_8);
        return file;
    }

    private void drain() {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                output.add(line);
            }
        } catch (IOException e) {
            // 进程被强杀时读流会抛：用例的断言已经覆盖「没等到就绪行」这种情况。
        }
    }

    @Override
    public void close() {
        process.destroy();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }
}