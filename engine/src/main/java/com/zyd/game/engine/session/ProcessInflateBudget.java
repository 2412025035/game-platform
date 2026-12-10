package com.zyd.game.engine.session;

import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>进程级</b>解压预算（帧压缩 S1 的第二道安全边界，2026-12-10）。
 *
 * <h2>它补的是哪个洞</h2>
 * 每会话预算（{@link SessionImpl#tryChargeInflate(int)}）只限制了"<b>一个</b>连接能烧多少 CPU"。
 * 但攻击者可以开 N 个连接，让总量线性放大：每会话 8 MB/秒 × 100 个会话 = 800 MB/秒，
 * 而 inflate 约 1 GB/s —— 那就等于<b>一个核心被打满</b>，且每连接的开销都在 EventLoop 上。
 * 单连接预算是"防单点"，这里才是"防总量"。
 *
 * <h2>为什么是静态单例</h2>
 * 预算的对象是<b>整个 JVM 的 CPU</b>，不是某个引擎实例的。一个进程里通常只有一个引擎，
 * 但即使有多个（测试、多端点），它们烧的是同一个核 —— 所以计数必须共享。
 * {@link #reset()} 只给用例用（每个用例开始时清零，避免相互干扰）。
 *
 * <h2>取值依据（实测，不是拍的）</h2>
 * <ul>
 *   <li>inflate 吞吐约 <b>1 GB/s</b>（实测 64 KB ≈ 52 µs，单线程）；</li>
 *   <li>默认 {@link #DEFAULT_BYTES_PER_SECOND} = <b>64 MB/秒</b> ≈ <b>64 ms CPU/秒</b>
 *       = 单核 <b>6.4%</b>；按默认 4 个 IO worker 摊开是每人 1.6%
 *       —— 小于一次 GC 停顿的抖动，对正常转发没有可感影响；</li>
 *   <li>正常业务的上行总量是<b>几十 KB/秒</b>（压测端的 lane 模式也只有 MB/秒量级），
 *       所以 64 MB/秒 留了约 3 个数量级的余量。</li>
 * </ul>
 *
 * <h2>与每会话预算的关系</h2>
 * 两道都过才解压：先扣会话（防单点），再扣进程（防总量）。
 * 顺序有讲究 —— 先扣小的那个，被拒的概率更高，能更早短路；而且会话预算被拒时
 * 不应该消耗进程预算（否则一个坏会话能把全局额度吃光）。
 *
 * <h2>近似计数（刻意）</h2>
 * 窗口起点 {@code volatile} 读、计数原子累加：多个 IO 线程同时跨窗口时可能多放行一次窗口的量。
 * 这是<b>上限</b>而不是计费，多放行一个窗口不会造成问题；为了精确性给每帧加锁反而会把
 * 热路径变慢（而这条路径本来只在压缩帧上）。
 *
 * <h2>已知的 DoS 权衡（写清楚，别当成没这回事）</h2>
 * 额度耗尽时<b>所有</b>会话都解不了压缩帧 —— 包括正常玩家。也就是说攻击者可以让"本秒内所有人
 * 的压缩请求一起被丢"。这是刻意的取舍：被丢的压缩帧里是<b>请求</b>，客户端会感知到超时；
 * 而另一种选择是"让 CPU 打满"——那会让<b>所有</b>流量（含没压缩的）一起卡死，代价更大。
 * 缓解手段是客户端侧的重试 + 服务端丢弃时不关会话（连接不会断，只是这一帧丢）。
 * 真要彻底解决需要按来源 IP 分桶，那就超出传输层的职责了。
 *
 * <p>
 * 并发约定：全静态、无锁（原子累加）。{@link #tryAcquire(int)} 可从任意 IO 线程并发调用。
 */
public final class ProcessInflateBudget {

    /**
     * 默认每秒允许解出的总字节数（64 MB/秒 ≈ 单核 6.4%，推导见类注释）。
     * <p>
     * 它不是配置项：把它做成配置只会让"部署时少配一个键"变成"保护静默失效"，
     * 而这条保护一旦失效的症状是"CPU 高但看不出谁在干什么"。要调就改代码并更新这条注释。
     */
    public static final int DEFAULT_BYTES_PER_SECOND = 64 * 1024 * 1024;

    private static volatile int bytesPerSecond = DEFAULT_BYTES_PER_SECOND;
    private static volatile long windowStartNS;
    private static final AtomicLong BYTES_IN_WINDOW = new AtomicLong();

    private ProcessInflateBudget() {
    }

    /**
     * 尝试扣一次进程级预算（<b>必须在 inflate 之前调用</b>，且在会话预算之后）。
     *
     * @param declaredBytes 压缩帧里声明的解压后字节数
     * @return {@code true} = 进程级额度够；{@code false} = 超总量，调用方应<b>丢这一帧</b>
     */
    public static boolean tryAcquire(int declaredBytes) {
        long now = System.nanoTime();
        long start = windowStartNS;
        if (start == 0L || now - start >= 1_000_000_000L) {
            windowStartNS = now;
            BYTES_IN_WINDOW.set(0);
        }
        long used = BYTES_IN_WINDOW.addAndGet(Math.max(0, declaredBytes));
        return used <= bytesPerSecond;
    }

    /**
     * 当前窗口内<b>申请</b>的总字节数（排障用）。
     *
     * <p>
     * <b>口径说明（容易看错）</b>：它包含<b>被拒</b>的那些请求，所以数值可能远大于上限
     * （例如 200 个会话各申请 1 MB、上限 64 MB 时它显示 200 MB，而实际只放行 64 MB）。
     * 它的用途是判断"是攻击还是正常流量涨了"：持续贴上限 = 有人在刷；偶尔尖一下 = 正常突发。
     * <b>不要</b>拿它当"实际解压了多少字节"。
     */
    public static long bytesInCurrentWindow() {
        return BYTES_IN_WINDOW.get();
    }

    /** 当前生效的上限（排障用）。 */
    public static int bytesPerSecond() {
        return bytesPerSecond;
    }

    /**
     * 把额度与窗口清零（<b>只给用例</b>）。
     * <p>
     * 用例之间共享同一个 JVM 静态状态，不重置会出现"上一个用例把额度吃光、下一个用例莫名被拒"——
     * 那种失败看起来像逻辑错，实际是测试隔离没做。
     * <p>
     * <b>为什么是 {@code public}</b>：用例分布在 {@code session}（预算本身）与 {@code transport}
     * （调用点）两个包，包内可见会让后者够不着。生产代码不应调用它。
     */
    public static void reset() {
        windowStartNS = 0L;
        BYTES_IN_WINDOW.set(0);
        bytesPerSecond = DEFAULT_BYTES_PER_SECOND;
    }

    /**
     * 临时改额度（<b>只给用例</b>，测边界用），配套 {@link #reset()} 还原。
     * <p>
     * 生产上额度固定为 {@link #DEFAULT_BYTES_PER_SECOND}：它不是配置项（理由见类注释）。
     */
    public static void overrideBytesPerSecondForTest(int value) {
        bytesPerSecond = value;
    }
}
