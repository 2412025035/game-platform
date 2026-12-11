package com.zyd.game.engine.demo;

import java.io.File;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

import io.netty.channel.epoll.Epoll;

/**
 * <b>部署前自检</b>：这台机器上引擎会跑哪个传输实现、为什么，以及要不要改 classifier。
 *
 * <h2>我为什么写它（2026-10-20）</h2>
 * 我在 Windows 上开发，生产是 Linux。Linux 上 epoll 原生库没加载上时<b>不会报错</b> ——
 * 引擎静默退回 NIO，功能全对、只是吞吐与延迟更差。我踩过一次类似的形状（日志绑定缺失，
 * 启动失败但一行原因都没有），不想再让"生产悄悄降级"这种事靠人去猜。
 * 最常见的根因是 {@code netty.epoll.classifier}（打包时固定成 {@code linux-x86_64}）
 * 与目标机器架构不一致 —— ARM 服务器 / Apple Silicon 上的 Linux 容器都是 {@code aarch64}。
 * <p>
 * 所以我把它做成<b>可以远程执行、退出码可判定</b>的检查：在目标机器上跑一次、看结论即可，
 * 不需要先起引擎、也不需要我在旁边看日志。
 *
 * <h2>用法</h2>
 * <pre>
 * java -cp &lt;engine + engine-demo + 依赖&gt; com.zyd.game.engine.demo.CheckPlatform
 * </pre>
 * <b>退出码</b>：{@code 0} = 本机可以按预期跑（Linux 上 epoll 可用 / 非 Linux 上 NIO 是正常的）；
 * {@code 1} = <b>Linux 上 epoll 不可用</b>。我特意让这种情况返回 1，这样部署脚本能直接拦下来，
 * 而不是等人事后从容量数字里发现"怎么比开发机慢"。
 *
 * <h2>我检查什么、为什么是这几项</h2>
 * <ul>
 *   <li>OS / 架构 / JVM —— 与 classifier 比对的前提；</li>
 *   <li>{@code Epoll.isAvailable()} 与<b>不可用原因</b> —— 只说"可用/不可用"不够，
 *       我得知道为什么（{@code Epoll.unavailabilityCause()} 给的是真实原因，不是我的猜测）；</li>
 *   <li><b>classpath 里到底带了哪些 epoll 原生库</b>（扫 jar 的 {@code META-INF/native/}）——
 *       这是我加的最关键一项：文件名直接写着架构（{@code ..._x86_64.so} / {@code ..._aarch_64.so}），
 *       而 {@code isAvailable()} 只说成败、不告诉你"包里的库是给哪个 CPU 的"；</li>
 *   <li>UDP 的 {@code SO_RCVBUF}/{@code SO_SNDBUF} 默认值 —— 本项目按 {@code mtu} 设接收缓冲，
 *       但内核侧缓冲决定"突发时能排多少"。我把它打出来，是为了让"要不要调 sysctl"这个决定有依据，
 *       而不是凭感觉调大。</li>
 * </ul>
 *
 * <h2>为什么这里直写 {@code System.out}（我确认过不是漏改）</h2>
 * 这是给脚本/运维看的<b>报告出口</b>（仓库约定的例外之一）：输出要能重定向存档、能被 grep。
 * 走日志框架会带时间/级别前缀，反而破坏"远程执行 → 看一行结论"这个用法。引擎自己的日志仍走日志框架。
 */
public final class CheckPlatform {

    private CheckPlatform() {
    }

    public static void main(String[] args) {
        String os = System.getProperty("os.name", "");
        String arch = System.getProperty("os.arch", "");
        String javaVersion = System.getProperty("java.version", "");
        boolean linux = os.toLowerCase(Locale.ROOT).contains("linux");

        System.out.println("=== 引擎部署自检 ===");
        System.out.println("OS        : " + os + " " + System.getProperty("os.version", "") + " " + arch);
        System.out.println("JVM       : " + System.getProperty("java.vm.name", "") + " " + javaVersion);
        System.out.println("期望实现  : " + (linux ? "epoll（Linux 原生传输）" : "NIO（本平台没有 epoll，正常）"));

        boolean epollAvailable = Epoll.isAvailable();
        Throwable cause = epollAvailable ? null : Epoll.unavailabilityCause();
        System.out.println("epoll     : " + (epollAvailable ? "可用" : "不可用")
                + (cause == null ? "" : "（原因：" + cause + "）"));

        List<String> nativeLibs = findEpollNativeLibs();
        System.out.println("classpath 里的 epoll 原生库："
                + (nativeLibs.isEmpty() ? "（没找到）" : ""));
        for (String lib : nativeLibs) {
            System.out.println("  - " + lib);
        }

        String expectedSuffix = expectedNativeSuffix(arch);
        boolean hasExpected = false;
        for (String lib : nativeLibs) {
            if (lib.toLowerCase(Locale.ROOT).contains(expectedSuffix)) {
                hasExpected = true;
                break;
            }
        }
        System.out.println("本机架构应为 : *" + expectedSuffix + "* → "
                + (hasExpected ? "匹配" : "**不匹配**"));

        printUdpBufferSizes();

        System.out.println();
        if (linux && !epollAvailable) {
            System.out.println("[FAIL] 这台 Linux 机器跑不上 epoll，引擎会静默降级成 NIO："
                    + "功能正常但吞吐与延迟更差，压测数字不能与 epoll 环境比较。");
            System.out.println("       处置：把 game-platform/pom.xml 的 <netty.epoll.classifier> 改成 "
                    + classifierFor(arch) + "（当前架构 " + arch + "），重新打包；"
                    + "或明确接受 NIO 并把这一点写进容量结论的前提。");
            System.exit(1);
            return;
        }
        if (linux) {
            System.out.println("[OK] Linux + epoll 可用：引擎会走原生传输。"
                    + "压测数字可以与其它 epoll 环境比较（但不要与 Windows/NIO 的数比）。");
        } else {
            System.out.println("[OK] 非 Linux 平台（" + os + "）：NIO 是预期实现，引擎功能完整。"
                    + "注意：本机压测出的吞吐/延迟【不能】当作 Linux 生产环境的数字。");
        }
    }

    /**
     * 我扫 classpath 上的 jar，列出 {@code META-INF/native/} 下的 epoll 原生库条目。
     * <p>
     * 我把它当成"classifier 与架构是否匹配"的<b>直接证据</b>：jar 里带的文件名就写着架构
     * （{@code libnetty_transport_native_epoll_x86_64.so} / {@code ..._aarch_64.so}），
     * 而 {@code Epoll.isAvailable()} 只告诉你"加载成功/失败"，不告诉你"为什么"。
     */
    private static List<String> findEpollNativeLibs() {
        List<String> found = new ArrayList<String>();
        String classPath = System.getProperty("java.class.path", "");
        for (String entry : classPath.split(File.pathSeparator)) {
            if (entry == null || entry.isEmpty() || !entry.toLowerCase(Locale.ROOT).endsWith(".jar")) {
                continue;
            }
            File file = new File(entry);
            if (!file.isFile()) {
                continue;
            }
            try (JarFile jar = new JarFile(file)) {
                Enumeration<JarEntry> entries = jar.entries();
                while (entries.hasMoreElements()) {
                    JarEntry e = entries.nextElement();
                    String name = e.getName();
                    if (name.startsWith("META-INF/native/") && name.toLowerCase(Locale.ROOT).contains("epoll")) {
                        found.add(name + "   ← " + file.getName());
                    }
                }
            } catch (Exception ignored) {
                // 我让读不了的 jar 静默跳过：自检工具自己不能成为故障点 ——
                // 一个坏 jar 只意味着"它没贡献原生库"，而这里要回答的是"有没有匹配本机架构的库"。
            }
        }
        return found;
    }

    /**
     * 本机架构对应的原生库文件名片段（Netty 的命名：x86_64 / aarch_64）。
     * <p>
     * 我用 Netty 自己的拼写而不是 {@code uname -m} 的返回值：判定要比对的是
     * <b>jar 里的文件名</b>，两者不一致时"看起来匹配、实际加载不上"。
     */
    static String expectedNativeSuffix(String arch) {
        String normalized = arch == null ? "" : arch.toLowerCase(Locale.ROOT);
        if (normalized.contains("aarch64") || normalized.contains("arm64")) {
            return "aarch_64";
        }
        if (normalized.contains("amd64") || normalized.contains("x86_64") || normalized.contains("x64")) {
            return "x86_64";
        }
        return normalized;
    }

    /**
     * 本机架构对应的 Maven classifier（写进处置建议里）。
     * <p>
     * 未知架构我给 x86_64：那是本项目最常见的部署目标，而"给一个可能不对但常见的建议"
     * 比"给空字符串"更有用 —— 前提是输出里同时打印了实际架构，让人能自己判断。
     */
    static String classifierFor(String arch) {
        String normalized = arch == null ? "" : arch.toLowerCase(Locale.ROOT);
        if (normalized.contains("aarch64") || normalized.contains("arm64")) {
            return "linux-aarch_64";
        }
        return "linux-x86_64";
    }

    /**
     * 我打印 UDP 的内核缓冲默认值。
     * <p>
     * <b>我为什么关心它</b>：本项目的接收缓冲（{@code udp.maxDatagramBytes} / {@code kcp.mtu}）
     * 决定"一次读多大"，而内核的 {@code SO_RCVBUF} 决定"突发时能排多少" —— 这是我把它打出来的原因：
     * 后者偏小时，丢包会出现在"服务端还没处理"这一侧，看起来却像"链路丢包"。
     * 有了这个数，"要不要调 sysctl"才是个可以判断的问题，而不是凭感觉。
     */
    private static void printUdpBufferSizes() {
        try (DatagramSocket socket = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0))) {
            System.out.println("UDP SO_RCVBUF: " + socket.getReceiveBufferSize() + " 字节");
            System.out.println("UDP SO_SNDBUF: " + socket.getSendBufferSize() + " 字节");
        } catch (Exception e) {
            System.out.println("UDP 缓冲探测失败：" + e);
        }
    }
}
