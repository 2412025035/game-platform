package com.zyd.game.engine.transport;

import com.zyd.game.engine.api.constants.ConfigConst;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.config.SystemPropertyKeys;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.nio.NioIoHandler;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>进程内共享</b>的一组 Netty event loop（1 个 boss + N 个 worker），带引用计数。
 *
 * <p>
 * <b>要解决什么问题</b>：过去每个传输引擎各起自己的一组 event loop
 * （{@code AbstractTransportEngine} 里 {@code new NioEventLoopGroup(...)}），
 * 于是"TCP + WebSocket 同时对外服务"的代价里多出一个 boss 线程，且 worker 线程的<b>上限</b>按引擎数翻倍。
 * 实测（2026-10-14 复测，空载、每个引擎各 1 个客户端、同一探针跑两遍）：
 * <table border="1">
 * <caption>共享 event loop 组前后：线程数实测对比</caption>
 * <tr><th></th><th>JVM 线程数</th><th>Netty 线程</th></tr>
 * <tr><td>1 个引擎</td><td>10</td><td>Boss×1 + Worker×1</td></tr>
 * <tr><td>2 个引擎（各起一组）</td><td>13</td><td>Boss×2 + Worker×2</td></tr>
 * <tr><td>2 个引擎（共享一组）</td><td>12</td><td>Boss×1 + Worker×2</td></tr>
 * </table>
 * 空载省下的是那个 boss 线程；满载时差距更大：{@code NIO_EVENT_LOOP_THREAD_NUM = 4} 是<b>硬编码</b>的、
 * 不按核数缩放，所以"每引擎一组"在 4 核机器上开两个引擎最多就是 8 个 worker 线程，属过度订阅。
 * （每条完整数据见 {@code engine/copilot-instructions.md} §十八 —— 那里是唯一详细版。）
 *
 * <p>
 * <b>"谁负责关"（这是共享的真正难点）</b>：关一个引擎<b>不能</b>等于关组 ——
 * 那会把另一个还在服务的引擎一起关掉。所以：
 * <ul>
 * <li><b>引用计数</b>：第一个 {@link #acquire()} 建组，最后一个 {@link #release()} 关组；</li>
 * <li><b>关自己监听不再依赖关 boss 组</b>：引擎回滚时显式
 * {@code serverChannel.close()}（见 {@code AbstractTransportEngine#_rollbackOnce}）——
 * 旧实现是靠 {@code shutdownGracefully()} 顺带关掉监听 socket 的，共享之后那条路走不通；</li>
 * <li><b>关掉的组不能复用</b>：Netty 的 {@code EventLoopGroup} 一旦 shutdown 就不能再用，
 * 所以计数归零后把引用丢掉，下次 {@code acquire()} <b>重新建</b>一组 ——
 * 这样"同一 JVM 里先关再起一个新引擎"仍然可用（引擎文档本来就这么建议）。</li>
 * </ul>
 *
 * <p>
 * <b>接线状态（2026-10-14）：已接线</b> —— {@code AbstractTransportEngine} 在 {@code _executeOnce}
 * 里 {@code acquire()}、在 {@code _rollbackOnce} 里<b>先显式关自己的监听 Channel、再</b>
 * {@code release()}。判据是 {@code MultiTransportServeTest}：两个引擎的
 * {@code bootstrap.config().group()} 必须是<b>同一个实例</b>，且 boss/worker 的 executor 数量
 * 不随引擎个数增长。
 *
 * <p>
 * <b>并发约定</b>：{@code acquire()} / {@code release()} 可能来自启动线程与关闭线程，
 * 用 {@link ReentrantLock} 串行化（本模块禁 {@code synchronized}）。
 * 字段 {@code refCount} 只在锁内读写；{@code boss} / {@code worker} 建好后不可变。
 * 关组在锁<b>外</b>做（{@code shutdownGracefully().sync()} 会阻塞到线程终止，不该占着锁）。
 *
 * <p>
 * <b>取舍（别高估）</b>：共享之后两种协议共用同一组 IO 线程 —— 总线程数是"1 boss + N worker"
 * 而不是"N × (1 + N)"。代价是负载不再按协议隔离：一个协议把 worker 占满时，另一个协议的
 * 连接也会排队等同一批线程。需要隔离时应当分成两个 JVM，而不是回到"每引擎一组"。
 */
final class TransportEventLoopGroups {

    /** 保护 {@link #current} 与 {@link #refCount}；见类注释的并发约定。 */
    private static final ReentrantLock LOCK = new ReentrantLock();

    /** 当前共享组；没有使用者时为 {@code null}（下次 acquire 会新建）。 */
    private static TransportEventLoopGroups current;

    private final boolean epoll;
    private final EventLoopGroup boss;
    private final EventLoopGroup worker;
    /** 本组创建时使用的 worker 线程数（只用于"第二个引擎传了不同值"的告警）。 */
    private final int workerThreads;
    private int refCount;

    private TransportEventLoopGroups(boolean epoll, int workerThreads) {
        this.epoll = epoll;
        this.workerThreads = workerThreads;
        this.boss = newEventLoopGroup(epoll, true, workerThreads);
        this.worker = newEventLoopGroup(epoll, false, workerThreads);
    }

    /**
     * 决定用不用 epoll：默认 {@code auto}（有就用），可用系统属性强制。
     * <p>
     * <b>为什么要有强制开关</b>：要回答"epoll 比 NIO 快多少"，必须<b>同一内核</b>下只换实现。
     * 2026-10-27 实测踩到反例：拿 Windows/NIO 的 35 197 往返/秒 与 WSL2/epoll 的 27 161 相减，
     * 得到的"epoll 更慢"完全是虚拟化网络栈的差别 —— 那组数字不能相减。
     * <p>
     * <b>{@code epoll} 取不到就抛</b>（不是回退）：静默降级会让"我在量 epoll"变成一句假前提，
     * 而这正是这个开关存在的唯一理由。{@code nio} 则允许在 epoll 可用的机器上强制走对照档。
     * <p>
     * <b>非法取值也抛</b>：拼错（例如 {@code epol}）不许静默当 {@code auto} ——
     * 那会让一次「我以为在测 epoll」的实验悄悄变成 auto，而结果看起来完全正常。
     */
    private static boolean resolveEpoll() {
        return resolveEpoll(requestedImpl());
    }

    /** 系统属性里请求的实现（已归一化为小写）；没写时是 {@code auto}。 */
    private static String requestedImpl() {
        String requested = System.getProperty(SystemPropertyKeys.TRANSPORT_IMPL, "auto");
        return requested == null ? "auto" : requested.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private static boolean resolveEpoll(String normalized) {
        boolean available = Epoll.isAvailable();
        switch (normalized) {
            case "auto":
                return available;
            case "nio":
                return false;
            case "epoll":
                if (available) {
                    return true;
                }
                throw new IllegalStateException("<TransportEventLoopGroups> " + SystemPropertyKeys.TRANSPORT_IMPL
                        + "=epoll 要求跑 epoll，但本机取不到（当前已回退 NIO）。"
                        + " 请删掉这个属性用 auto，或在 Linux 上确认 netty-transport-native-epoll 的原生库可用"
                        + "（classifier 要与目标架构一致：linux-x86_64 / linux-aarch64）。"
                        + " 取不到 epoll 的原因：" + Epoll.unavailabilityCause());
            default:
                throw new IllegalStateException("<TransportEventLoopGroups> " + SystemPropertyKeys.TRANSPORT_IMPL
                        + "=" + normalized + " 不是合法取值（只接受 auto / nio / epoll）。"
                        + " 静默当成 auto 会让一次「我以为在测 epoll」的实验悄悄变成 auto。");
        }
    }

    /**
     * 取用共享组（没有就新建一组），worker 线程数沿用 {@link ConfigConst#NIO_EVENT_LOOP_THREAD_NUM}。
     * <p>
     * 保留这个重载是为了包内单测（它们不关心线程数）；生产路径用
     * {@link #acquire(int)} 把 {@code engine.yaml} 的 {@code ioWorkerThreads} 传进来。
     *
     * @return 当前共享组（同一个 JVM 里的多个传输引擎拿到的是<b>同一个</b>对象）
     */
    static TransportEventLoopGroups acquire() {
        return acquire(ConfigConst.NIO_EVENT_LOOP_THREAD_NUM);
    }

    /**
     * 取用共享组，并指定 worker 线程数（<b>只在首次创建时生效</b>）。     *
     * <p>
     * <b>为什么"只在首次创建生效"而不是报错</b>：组是进程级共享的，多个引擎共用一组线程是
     * 有意的设计（见类注释）。第二个引擎配了不同的 {@code ioWorkerThreads} 时，
     * 重建组会打断第一个引擎的连接 —— 所以这里<b>沿用已建好的组并告警</b>，
     * 告警里说明"以第一次的值为准"。要换线程数必须重启进程。
     *
     * @param workerThreads 期望的 worker 线程数（{@code > 0}）
     * @return 当前共享组（同一个 JVM 里的多个传输引擎拿到的是<b>同一个</b>对象）
     * @throws IllegalStateException 线程数非正数
     */
    static TransportEventLoopGroups acquire(int workerThreads) {
        if (workerThreads <= 0) {
            throw new IllegalStateException("<TransportEventLoopGroups> worker 线程数必须为正数，实际=" + workerThreads
                    + "（engine.yaml 的 ioWorkerThreads=0 表示沿用默认值，非 0 时必须是正数）。");
        }
        LOCK.lock();
        try {
            if (current == null) {
                String requested = requestedImpl();
                boolean epoll = resolveEpoll(requested);
                current = new TransportEventLoopGroups(epoll, workerThreads);
                logChoice(requested, epoll, workerThreads);
            } else if (current.workerThreads != workerThreads) {
                EngineLogger.defaultLog.warn("<TransportEventLoopGroups> 共享 event loop 组已按首次参数创建"
                                + "（{} worker 线程），本次请求的 ioWorkerThreads={} 不会生效。"
                                + "组是进程级共享的：要换线程数必须重启进程。",
                        current.workerThreads, workerThreads);
            }
            current.refCount++;
            return current;
        } finally {
            LOCK.unlock();
        }
    }

    /**
     * 打出"这次到底用了哪个传输实现、为什么"。
     * <p>
     * <b>为什么必须分三种情况</b>（2026-10-27 加）：强制 {@code nio} 与"Linux 上取不到 epoll"
     * 是两件完全不同的事 —— 前者是用户要的对照组，后者是环境降级。两者若打同一句话，
     * 读日志的人会把一次<b>有意</b>的对照实验读成"这台机器缺原生库"，进而去查 classifier。
     * 实测踩到：`--transport-impl=nio` 的输出与真降级一字不差。
     * <p>
     * 另外两种情况必须可见：Linux 上取不到 epoll 用 <b>WARN</b>（"生产静默降级"是本仓库
     * 明确要避免的形状），Windows 上取不到用 INFO（那本来就是正常情况）。
     */
    private static void logChoice(String requested, boolean epoll, int workerThreads) {
        if (epoll) {
            EngineLogger.defaultLog.info("<TransportEventLoopGroups> 创建共享 event loop 组：{} boss + {} worker 线程"
                            + "（epoll=true：Linux 原生传输{}）",
                    ConfigConst.NIO_EVENT_LOOP_BOSS_THREAD_NUM, workerThreads,
                    "epoll".equals(requested) ? "，按 " + SystemPropertyKeys.TRANSPORT_IMPL + "=epoll 强制" : "");
            return;
        }
        if ("nio".equals(requested)) {
            EngineLogger.defaultLog.info("<TransportEventLoopGroups> 创建共享 event loop 组：{} boss + {} worker 线程"
                            + "（epoll=false：按 {}={} 强制使用 NIO，这是对照组，不是降级）",
                    ConfigConst.NIO_EVENT_LOOP_BOSS_THREAD_NUM, workerThreads,
                    SystemPropertyKeys.TRANSPORT_IMPL, requested);
            return;
        }
        Throwable cause = Epoll.unavailabilityCause();
        boolean linux = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("linux");
        String detail = "（epoll=false：已回退 NIO。原因："
                + (cause == null ? "Netty 未给出原因" : cause.toString()) + "）。"
                + "常见原因是 netty.epoll.classifier 与目标架构不一致（x86_64 / aarch64）；"
                + "此时功能正常但吞吐与延迟都比 epoll 差，压测数字不能与 epoll 环境比较。"
                + "自检工具：com.zyd.game.engine.demo.CheckPlatform";
        if (linux) {
            EngineLogger.defaultLog.warn("<TransportEventLoopGroups> 创建共享 event loop 组：{} boss + "
                            + "{} worker 线程 —— 【Linux 上却没跑上 epoll】" + detail,
                    ConfigConst.NIO_EVENT_LOOP_BOSS_THREAD_NUM, workerThreads);
        } else {
            EngineLogger.defaultLog.info("<TransportEventLoopGroups> 创建共享 event loop 组：{} boss + "
                            + "{} worker 线程" + detail,
                    ConfigConst.NIO_EVENT_LOOP_BOSS_THREAD_NUM, workerThreads);
        }
    }

    /**
     * 归还共享组；<b>最后一个</b>归还者才真正关闭它。
     *
     * <p>
     * 归还的不是当前共享组时只告警不动作（那说明 acquire / release 不配对，
     * 减错对象会把新组提前关掉）。这条路径不该出现，所以它必须<b>可见</b>。
     */
    void release() {
        LOCK.lock();
        try {
            if (this != current) {
                EngineLogger.shutdownLog.warn("<TransportEventLoopGroups> release 的不是当前共享组"
                        + "（acquire/release 不配对？本次不减计数）");
                return;
            }
            refCount--;
            if (refCount > 0) {
                return;
            }
            current = null;
        } finally {
            LOCK.unlock();
        }
        shutdown();
    }

    /** 本组是否用 epoll（决定 {@code ServerBootstrap.channel(...)} 选哪个 Channel 实现）。 */
    boolean isEpoll() {
        return epoll;
    }

    EventLoopGroup boss() {
        return boss;
    }

    EventLoopGroup worker() {
        return worker;
    }

    private void shutdown() {
        EngineLogger.shutdownLog.debug("<TransportEventLoopGroups> 最后一个使用者已归还，关闭共享 event loop 组");
        shutdownOne(boss, "boss");
        shutdownOne(worker, "worker");
    }

    private static void shutdownOne(EventLoopGroup group, String what) {
        if (group == null) {
            return;
        }
        try {
            group.shutdownGracefully().sync();
        } catch (InterruptedException e) {
            // 恢复中断标志：吞掉它会让"关服时被中断"这条路径静默失效，
            // 上层关闭线程无法感知，可能继续跑完剩余步骤（而资源其实没关干净）。
            Thread.currentThread().interrupt();
            EngineLogger.shutdownLog.warn("<TransportEventLoopGroups> interrupted while waiting {} shutdown", what, e);
        }
    }

    private static EventLoopGroup newEventLoopGroup(boolean isEpoll, boolean isBoss, int workerThreads) {
        int threadNum = isBoss ? ConfigConst.NIO_EVENT_LOOP_BOSS_THREAD_NUM : workerThreads;
        String identifyKey = isBoss ? "Boss" : "Worker";
        if (isEpoll) {
            return new MultiThreadIoEventLoopGroup(threadNum, new ThreadFactory() {
                private final AtomicInteger counter = new AtomicInteger(0);

                @Override
                public Thread newThread(Runnable r) {
                    return new Thread(r, String.format("Epoll--%sEventLoop-%d", identifyKey, counter.getAndIncrement()));
                }
            }, EpollIoHandler.newFactory());
        }
        return new MultiThreadIoEventLoopGroup(threadNum, new ThreadFactory() {
            private final AtomicInteger counter = new AtomicInteger(0);

            @Override
            public Thread newThread(Runnable r) {
                return new Thread(r, String.format("Nio--%sEventLoop--%d", identifyKey, counter.getAndIncrement()));
            }
        }, NioIoHandler.newFactory());
    }
}
