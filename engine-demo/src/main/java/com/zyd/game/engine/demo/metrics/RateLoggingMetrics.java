package com.zyd.game.engine.demo.metrics;

import com.zyd.game.engine.api.metrics.EngineMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>可直接跑的 {@link EngineMetrics} 样例：回调里只累加，秒级速率与压缩比交给独立线程打印</b>
 * （帧压缩 T2，2026-12-11 加）。
 *
 * <h2>它为什么存在</h2>
 * {@link EngineMetrics#onOutboundBytes(int)} 落地后，全仓没有一个实现者：接口 javadoc 里的
 * 「压缩省了百分之几」与「出口利用率」两条式子因此只活在文档里 —— 运维拿到引擎仍然不知道
 * 这两个数该从哪来、该怎么算。本类把这两条式子做成能直接跑的代码，而不是再写一段说明。
 *
 * <h2>为什么必须分成「累加」与「打印」两层</h2>
 * 接口 javadoc 的硬约束是回调在 Netty EventLoop 上、<b>不许阻塞、不许抛异常、不许拼字符串</b>。
 * 于是本类：回调里只做 {@link AtomicLong#addAndGet(long)} 与 {@link AtomicLong#incrementAndGet()}（零分配）；
 * 唯一的格式化与 IO 发生在<b>另一个线程</b>上（{@link #start()} 起的单线程调度器，默认 1 秒一次）。
 * 把这两件事混在一起是最常见的写法，也正是这个样例想替人避开的错。
 *
 * <h2>三行日志怎么读</h2>
 * <ul>
 *   <li>出口：{@code out=... B/s} 是<b>业务响应</b>的出站字节速率。口径照抄接口 javadoc：
 *       整帧 = 长度前缀(4) + 类型(1) + 体，压缩生效时是<b>压缩后</b>的值；不含 TCP/IP 头、
 *       KCP 分片/重传、AEAD 的 nonce+tag。要算「链路利用率」请用网卡/云监控，要算
 *       「压缩省了多少」用它是对的（前后两段的下层开销相同）。</li>
 *   <li>压缩：{@code 压缩比} = 窗口内明文字节 / 压缩后字节，<b>只统计成功解压的帧</b>
 *       （{@code ok=false} 的帧没有可信的明文长度，混进来会把比值算小）。
 *       窗口内一帧压缩帧都没有时写 {@code n/a} 而不是 {@code 0.00x} ——
 *       「窗口内没有压缩帧」与「压缩没有效果」是两件事，混写会让人去查一个不存在的问题
 *       （同一条口径见 {@code windowbench/docs/04-own-engine-baseline.md} 的 {@code 0/0（n/a）} 与
 *       {@code 0/N（0.0%）}）。</li>
 *   <li>灰度：{@code 明文 CmdPb} 与 {@code 压缩 ok} 一起读就是升级进度，
 *       {@code 明文 CmdPb} 趋于 0 才叫「客户端全升级完」；{@code 背压拒绝} 非 0 说明
 *       吞吐已经被额度钉死（见接口 {@code onRequestRejected}）。</li>
 * </ul>
 *
 * <h2>它不做什么</h2>
 * <ul>
 *   <li><b>不注册自己</b>：注册是启动方的事（{@code GameServerEngine#setMetrics} 必须在
 *       {@code start()} 之前调用）。样例里若自行注册，就变成「一 import 就改变引擎行为」。</li>
 *   <li><b>不统计分类型明细</b>：接口的 {@code msgType} 是数值标签，映射成名字是采集端的事
 *       （接口 javadoc 明说「不要做字符串拼接」）。要按类型拆就自己加标签。</li>
 *   <li><b>不做耗时统计</b>：{@code onRequestHandled} 的 {@code durationNanos} 若要汇总成
 *       分位数，需要直方图结构，那是监控库的活，不是这个「最小可跑样例」的活。</li>
 * </ul>
 *
 * <h2>线程与生命周期</h2>
 * 回调可从任意线程进入（Netty EventLoop、会话调度线程、关服线程），计数器全部是
 * {@link AtomicLong}。<b>只允许调一次 {@link #start()}</b>（重复调是幂等的空操作），
 * 进程退出前调 {@link #close()}；定时线程是 daemon，忘了 close 也不会拖住 JVM 退出，
 * 但那样最后一段速率不会被打出来。
 */
public final class RateLoggingMetrics implements EngineMetrics {

    /** 样例的日志出口：走 SLF4J（本模块已带 log4j2 绑定，见 {@code LoggingBindingTest}）。 */
    private static final Logger LOG = LoggerFactory.getLogger(RateLoggingMetrics.class);

    /** 默认采样间隔（秒）。1 秒够看出趋势，又不至于把日志刷爆。 */
    private static final long DEFAULT_INTERVAL_SECONDS = 1;

    /** 出站字节累计（{@code onOutboundBytes}，一帧一个收件人一次）。 */
    private final AtomicLong outboundBytes = new AtomicLong();
    /** 出站响应次数（{@code onOutboundFrame}，每次 sendResponse 一次，与上一项口径不同、不能相加）。 */
    private final AtomicLong outboundFrames = new AtomicLong();
    /** 入站整帧数。 */
    private final AtomicLong inboundFrames = new AtomicLong();
    /** 成功解压的压缩帧数（{@code onCompressedFrame(ok=true)}）。 */
    private final AtomicLong compressedOk = new AtomicLong();
    /** 被拒的压缩帧数（{@code onCompressedFrame(ok=false)}）。灰度期它必须恒为 0。 */
    private final AtomicLong compressedFail = new AtomicLong();
    /** 成功解压帧的<b>压缩后</b>线上字节累计（压缩比的分子分母只取这一批）。 */
    private final AtomicLong compressedWireBytes = new AtomicLong();
    /** 成功解压帧的<b>明文</b>字节累计。 */
    private final AtomicLong compressedPlainBytes = new AtomicLong();
    /** 未压缩的 CmdPb 请求数（灰度进度指标）。 */
    private final AtomicLong cleartextCmdPb = new AtomicLong();
    /** 背压拒绝数。 */
    private final AtomicLong requestRejected = new AtomicLong();
    /** 会话建立/关闭数。 */
    private final AtomicLong sessionsOpened = new AtomicLong();
    private final AtomicLong sessionsClosed = new AtomicLong();

    /** 定时线程；{@code null} = 尚未启动或已关闭。只在 {@link #start()} / {@link #close()} 里读写。 */
    private ScheduledExecutorService scheduler;
    /**
     * 保护 {@link #scheduler} 的「判空 + 赋值」与 {@link #close()} 的「判空 + 关闭」。
     * <p>
     * 用显式锁而不是 {@code synchronized}：本仓库禁止在 src/main/java 里用监视器锁关键字
     * （JDK 25 虚拟线程下会 pin 载体线程，见 {@code SourceHygieneTest}）。互斥路径只有两条：
     * {@link #start()} 与 {@link #close()}，都不在热路径上。
     */
    private final ReentrantLock lifecycleLock = new ReentrantLock();
    /** 上一次采样点。只在定时线程上读写（同一线程串行执行，所以不加锁也不 volatile）。 */
    private Snapshot last;
    private long lastNanos;

    /** 收到一条完整入站帧。 */
    @Override
    public void onInboundFrame(byte msgType, int frameBytes) {
        inboundFrames.incrementAndGet();
    }

    /** 发出一个响应（每次 sendResponse 一次，不是每个收件人一次）。 */
    @Override
    public void onOutboundFrame(byte msgType, int recipients) {
        outboundFrames.incrementAndGet();
    }

    /** 一帧响应真的交给了会话（出站字节，压缩生效时是压缩后的整帧字节）。 */
    @Override
    public void onOutboundBytes(int bytes) {
        if (bytes > 0) {
            outboundBytes.addAndGet(bytes);
        }
    }

    /** 一条请求被背压拒绝。 */
    @Override
    public void onRequestRejected() {
        requestRejected.incrementAndGet();
    }

    /** 一条会话建立。 */
    @Override
    public void onSessionOpened() {
        sessionsOpened.incrementAndGet();
    }

    /** 一条会话关闭。 */
    @Override
    public void onSessionClosed() {
        sessionsClosed.incrementAndGet();
    }

    /**
     * 一个压缩帧被处理。
     * <p>
     * 只有 {@code ok=true} 的帧才累加字节：被拒时接口保证 {@code plainBytes} 为 0
     * （没有可信的明文长度），把它算进压缩比会让比值假性变小。
     */
    @Override
    public void onCompressedFrame(boolean ok, int wireBytes, int plainBytes) {
        if (ok) {
            compressedOk.incrementAndGet();
            compressedWireBytes.addAndGet(wireBytes);
            compressedPlainBytes.addAndGet(plainBytes);
        } else {
            compressedFail.incrementAndGet();
        }
    }

    /** 一条未压缩的 CmdPb 请求（灰度期「还有多少没升级」的唯一读数）。 */
    @Override
    public void onCleartextCmdPbRequest(byte msgType) {
        cleartextCmdPb.incrementAndGet();
    }

    /**
     * 取当前累计快照（非破坏性）。
     * <p>
     * 它<b>不重置</b>计数器：速率由两次快照的差算出来，重置会让「累计数」与「速率」两个口径
     * 互相污染（那种实现里同一个字段一会儿是总量一会儿是增量，读日志的人无法判断）。
     *
     * @return 当前累计值
     */
    public Snapshot snapshot() {
        return new Snapshot(
                outboundBytes.get(), outboundFrames.get(), inboundFrames.get(),
                compressedOk.get(), compressedFail.get(),
                compressedWireBytes.get(), compressedPlainBytes.get(),
                cleartextCmdPb.get(), requestRejected.get(),
                sessionsOpened.get(), sessionsClosed.get());
    }

    /**
     * 启动秒级上报（幂等：重复调用是空操作）。
     * <p>
     * 线程是 daemon 且名字固定（{@code engine-metrics-rate}），方便 jstack 里一眼认出。
     * 第一次打印在 1 秒之后 —— 立刻打印的第一行必然是空窗口，那种「全 0」行只会误导。
     */
    public void start() {
        lifecycleLock.lock();
        try {
            if (scheduler != null) {
                return;
            }
            last = snapshot();
            lastNanos = System.nanoTime();
            scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "engine-metrics-rate");
                thread.setDaemon(true);
                return thread;
            });
            scheduler.scheduleAtFixedRate(this::reportOnce,
                    DEFAULT_INTERVAL_SECONDS, DEFAULT_INTERVAL_SECONDS, TimeUnit.SECONDS);
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * 停止秒级上报（幂等）。已关闭时是空操作。
     * <p>
     * 用 {@code shutdownNow()} 而不是 {@code shutdown()}：上报线程里没有必须完成的工作，
     * 而关闭路径上多等一秒没有意义。
     */
    public void close() {
        lifecycleLock.lock();
        try {
            if (scheduler == null) {
                return;
            }
            scheduler.shutdownNow();
            scheduler = null;
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * 一次采样并打印三行。
     * <p>
     * 这里必须吞掉异常：{@code scheduleAtFixedRate} 的任务一旦抛出，后续执行会被<b>静默取消</b>
     * （现象是「速率日志打了几行就没了」，比直接报错更难查）。
     */
    private void reportOnce() {
        try {
            long now = System.nanoTime();
            Snapshot current = snapshot();
            // last / lastNanos 只在定时线程上读写：初值由 start() 在提交任务之前写入
            // （Executor 的提交建立了 happens-before），之后只有本线程更新，不需再加锁。
            Delta delta = between(last, current, now - lastNanos);
            last = current;
            lastNanos = now;
            for (String line : describe(delta)) {
                LOG.info(line);
            }
        } catch (RuntimeException e) {
            LOG.warn("秒级速率采样失败（本条已跳过，定时器继续）：{}", e.toString());
        }
    }

    /**
     * 由两次快照与经过的纳秒数算出窗口增量、速率与压缩比（<b>纯函数</b>）。
     * <p>
     * 它不读时钟、不碰任何字段 —— 用例因此可以喂「假时间推进」而不 sleep，
     * 也不会因为机器忙而抖动（见 {@code RateLoggingMetricsTest}）。
     *
     * @param prev         上一次快照
     * @param cur          这一次快照
     * @param elapsedNanos 两次快照之间经过的纳秒数（{@code System.nanoTime()} 的差）
     * @return 窗口增量与派生速率
     * @throws IllegalArgumentException 经过时长 {@code <= 0}，或某个计数器在 {@code cur} 里比 {@code prev} 小
     */
    public static Delta between(Snapshot prev, Snapshot cur, long elapsedNanos) {
        if (elapsedNanos <= 0) {
            throw new IllegalArgumentException(
                    "elapsedNanos 必须大于 0（它是 System.nanoTime() 的差值），收到 " + elapsedNanos);
        }
        return new Delta(elapsedNanos,
                deltaOf(prev.outboundBytes(), cur.outboundBytes(), "outboundBytes"),
                deltaOf(prev.outboundFrames(), cur.outboundFrames(), "outboundFrames"),
                deltaOf(prev.inboundFrames(), cur.inboundFrames(), "inboundFrames"),
                deltaOf(prev.compressedOk(), cur.compressedOk(), "compressedOk"),
                deltaOf(prev.compressedFail(), cur.compressedFail(), "compressedFail"),
                deltaOf(prev.compressedWireBytes(), cur.compressedWireBytes(), "compressedWireBytes"),
                deltaOf(prev.compressedPlainBytes(), cur.compressedPlainBytes(), "compressedPlainBytes"),
                deltaOf(prev.cleartextCmdPb(), cur.cleartextCmdPb(), "cleartextCmdPb"),
                deltaOf(prev.requestRejected(), cur.requestRejected(), "requestRejected"),
                deltaOf(prev.sessionsOpened(), cur.sessionsOpened(), "sessionsOpened"),
                deltaOf(prev.sessionsClosed(), cur.sessionsClosed(), "sessionsClosed"));
    }

    /**
     * 把窗口增量格式化成三行（出口 / 压缩 / 灰度）。
     * <p>
     * 三行而不是一行：这三组数回答的是三个不同问题，挤在一行里没人能一眼读完。
     * 数字一律用 {@link Locale#ROOT} 格式化 —— 跟部署机器的 locale 走会出现
     * 「小数点变逗号」这种只有导出 CSV 时才发现的问题。
     *
     * @param delta 窗口增量
     * @return 三行文本（顺序即打印顺序）
     */
    public static String[] describe(Delta delta) {
        String ratio = delta.hasCompression()
                ? String.format(Locale.ROOT, "%.2fx", delta.compressionRatio())
                : "n/a（窗口内没有压缩帧）";
        return new String[] {
                String.format(Locale.ROOT,
                        "[metrics] 出口：out=%.0f B/s（窗口 %d B）  响应帧=%.0f/s  入站帧=%.0f/s  会话 +%d/-%d",
                        delta.outboundBytesPerSecond(), delta.outboundBytes(),
                        delta.outboundFramesPerSecond(), delta.inboundFramesPerSecond(),
                        delta.sessionsOpened(), delta.sessionsClosed()),
                String.format(Locale.ROOT,
                        "[metrics] 压缩：ok=%.0f/s  fail=%.0f/s（窗口 ok=%d fail=%d）  压缩比=%s"
                                + "（plain=%d B / wire=%d B，省 %d B）",
                        delta.compressedOkPerSecond(), delta.compressedFailPerSecond(),
                        delta.compressedOk(), delta.compressedFail(), ratio,
                        delta.compressedPlainBytes(), delta.compressedWireBytes(), delta.savedBytes()),
                String.format(Locale.ROOT,
                        "[metrics] 灰度：明文 CmdPb=%.0f/s（窗口 %d）  背压拒绝=%.0f/s（窗口 %d）",
                        delta.cleartextCmdPbPerSecond(), delta.cleartextCmdPb(),
                        delta.requestRejectedPerSecond(), delta.requestRejected())
        };
    }

    /**
     * 窗口内某计数器必须单调不减。
     * <p>
     * 这条校验把「prev / cur 传反了」与「计数器被重置过」从「算出一个负数速率」变成一句明确的报错 ——
     * 负数速率在日志里只会被当成「机器空闲」读过去。
     */
    private static long deltaOf(long prev, long cur, String name) {
        long delta = cur - prev;
        if (delta < 0) {
            throw new IllegalArgumentException(name + " 在 cur 里比 prev 小（" + prev + " → " + cur
                    + "）：prev/cur 传反了，或计数器被重置过");
        }
        return delta;
    }

    /**
     * 一次累计采样。
     *
     * @param outboundBytes        出站字节累计
     * @param outboundFrames       出站响应次数累计
     * @param inboundFrames        入站帧累计
     * @param compressedOk         成功解压的压缩帧累计
     * @param compressedFail       被拒的压缩帧累计
     * @param compressedWireBytes  成功解压帧的压缩后字节累计
     * @param compressedPlainBytes 成功解压帧的明文字节累计
     * @param cleartextCmdPb       明文 CmdPb 累计
     * @param requestRejected      背压拒绝累计
     * @param sessionsOpened       会话建立累计
     * @param sessionsClosed       会话关闭累计
     */
    public record Snapshot(long outboundBytes, long outboundFrames, long inboundFrames,
                           long compressedOk, long compressedFail,
                           long compressedWireBytes, long compressedPlainBytes,
                           long cleartextCmdPb, long requestRejected,
                           long sessionsOpened, long sessionsClosed) {

        /** 全 0 快照（用例的起点；也方便手工构造「从零开始」的窗口）。 */
        public static final Snapshot ZERO =
                new Snapshot(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    /**
     * 一个窗口的增量与派生速率。
     *
     * @param elapsedNanos          窗口时长（纳秒，{@code > 0}）
     * @param outboundBytes         窗口内出站字节增量
     * @param outboundFrames        窗口内出站响应次数增量
     * @param inboundFrames         窗口内入站帧增量
     * @param compressedOk          窗口内成功解压帧增量
     * @param compressedFail        窗口内被拒压缩帧增量
     * @param compressedWireBytes  窗口内成功解压帧的压缩后字节增量
     * @param compressedPlainBytes 窗口内成功解压帧的明文字节增量
     * @param cleartextCmdPb        窗口内明文 CmdPb 增量
     * @param requestRejected       窗口内背压拒绝增量
     * @param sessionsOpened        窗口内会话建立增量
     * @param sessionsClosed        窗口内会话关闭增量
     */
    public record Delta(long elapsedNanos, long outboundBytes, long outboundFrames, long inboundFrames,
                        long compressedOk, long compressedFail,
                        long compressedWireBytes, long compressedPlainBytes,
                        long cleartextCmdPb, long requestRejected,
                        long sessionsOpened, long sessionsClosed) {

        /** @return 出站字节速率（B/s） */
        public double outboundBytesPerSecond() {
            return perSecond(outboundBytes);
        }

        /** @return 出站响应速率（次/s） */
        public double outboundFramesPerSecond() {
            return perSecond(outboundFrames);
        }

        /** @return 入站帧速率（帧/s） */
        public double inboundFramesPerSecond() {
            return perSecond(inboundFrames);
        }

        /** @return 压缩成功速率（帧/s） */
        public double compressedOkPerSecond() {
            return perSecond(compressedOk);
        }

        /** @return 压缩被拒速率（帧/s）。灰度期它必须恒为 0。 */
        public double compressedFailPerSecond() {
            return perSecond(compressedFail);
        }

        /** @return 明文 CmdPb 速率（次/s） */
        public double cleartextCmdPbPerSecond() {
            return perSecond(cleartextCmdPb);
        }

        /** @return 背压拒绝速率（次/s） */
        public double requestRejectedPerSecond() {
            return perSecond(requestRejected);
        }

        /**
         * 窗口内是否真的有过压缩帧。
         * <p>
         * 判据取「压缩后字节 {@code > 0}」而不是「帧数 {@code > 0}」：一个成功解压的帧必然有线上字节，
         * 而只有帧数没有字节时压缩比无从算起（除零）。
         *
         * @return {@code true} = 压缩比有意义
         */
        public boolean hasCompression() {
            return compressedWireBytes > 0;
        }

        /**
         * 压缩比 = 明文字节 / 压缩后字节（{@code > 1} 才是真的省了）。
         * <p>
         * {@link #hasCompression()} 为 {@code false} 时返回 0：调用方应据此打印 {@code n/a}，
         * 不要把 0 当成「压缩没有效果」。
         *
         * @return 压缩比；无压缩帧时为 0
         */
        public double compressionRatio() {
            return hasCompression() ? (double) compressedPlainBytes / (double) compressedWireBytes : 0.0;
        }

        /** @return 窗口内压缩省下的字节（明文 − 压缩后；无压缩帧时为 0） */
        public long savedBytes() {
            return compressedPlainBytes - compressedWireBytes;
        }

        private double perSecond(long count) {
            return (double) count * 1_000_000_000.0 / (double) elapsedNanos;
        }
    }
}