package com.zyd.game.windowbench.fleet;

import com.zyd.game.windowbench.client.GameServerConnection;
import com.zyd.game.windowbench.client.PbCodec;
import com.zyd.game.windowbench.client.Transport;
import com.zyd.game.windowbench.client.TransportFactory;
import com.zyd.game.windowbench.client.TransportSelector;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 虚拟玩家舰队：把 N 个虚拟玩家按"真实玩家上线的节奏"开起来，跑同一套业务脚本，收集指标。
 * <p>
 * 它回答的问题是压测工程最终要回答的那个：<b>这个服能承载多少玩家</b>。
 * 单模块窗口测试回答的是"Actor 框架能跑多少并发任务"，那是必要条件；
 * 这里回答的是充分条件 —— 一个玩家从建连、登录、到持续操作，整条链路都走通且能维持。
 *
 * <h2>执行模型：一个虚拟玩家一个虚拟线程</h2>
 * 玩家的每条请求都是"发一条、等一条"的阻塞节奏，用<b>虚拟线程</b>表达最自然：
 * 几千个玩家只需要几千个廉价的虚拟线程，而不是几千个平台线程（后者光栈就要几 GB，
 * 会把"承载量"测成"压测机能开多少线程"）。这和压测本身是 I/O 等待型负载是匹配的。
 * <p>
 * 需要限制平台线程数时把 {@code threads} 配成非 0，会退回固定线程池。
 *
 * <h2>四个阶段</h2>
 * <ol>
 *   <li><b>建连与登录</b>：错峰（{@code loginStaggerMs}）逐批上，并用
 *       {@code maxConcurrentLogins} 限制<b>在途登录数</b>（两者不是一回事，见
 *       {@link #loginPermits}）；登录失败单独计数，不和业务失败混在一起；</li>
 *   <li><b>稳态</b>：所有玩家在自己线程里反复跑脚本，直到时长到或次数到；</li>
 *   <li><b>收尾</b>：停止把新请求发出去，等在途请求自然结束（有上限，避免卡住）；</li>
 *   <li><b>合并</b>：把每个玩家私有的延迟直方图并进总表，算出分位数。</li>
 * </ol>
 *
 * <h2>登录风暴：为什么"错峰"不够，还要限在途数</h2>
 * 实测（2026-09-22，100 玩家、{@code --stagger=100}）：100ms 错峰看起来已经很慢，
 * 但<b>单次登录要 1~2 秒</b>（服务端要下发大量初始化数据），
 * 于是任何时刻都有约 20 个登录在途 —— 服务端的登录限流直接打满，
 * 回 {@code 2056 登录繁忙}，随后客户端重试又把已经登上的号顶下线（{@code 2006 被抢先登录}）。
 * 判据：{@code loginStaggerMs} 控制的是<b>起点间隔</b>，真正决定服务端瞬时压力的是
 * <b>在途登录数 = 单次登录耗时 / 起点间隔</b>。所以这两条都要有：
 * 错峰管"多快起一批"，{@link #loginPermits} 管"同时最多几个"。
 *
 * <h2>账号从哪来</h2>
 * 两条路线（二选一，见 {@code FleetConfig.accountOf} 的说明）：
 * <ul>
 *   <li><b>账号池</b>（{@code accountPoolFile} 配置）：固定号跨轮次复用，
 *       同号不并发发放 + 归还后过冷却期；</li>
 *   <li><b>每轮新号</b>（默认）：{@code <前缀>-<运行戳>-<序号>}，靠名字不同避免顶号。</li>
 * </ul>
 *
 * <h2>断连怎么办</h2>
 * 服务端在压力下会主动断连（踢人、过载保护）。默认<b>重连并计数</b>：
 * 把断连当成"服务端的行为"记录下来，同时让压测继续 —— 如果直接失败退出，
 * 拿到的只是"第一个断连出现时的玩家数"，而不是"能稳定承载多少"。
 * 重连次数本身就是重要指标：稳态区间里频繁重连说明已经过载了。
 */
public final class PlayerFleet implements AutoCloseable {

    private final FleetConfig config;
    private final PbCodec codec;
    private final PlayerScript script;
    private final FleetMetrics metrics = new FleetMetrics();
    private final List<VirtualPlayer> players = Collections.synchronizedList(new ArrayList<>());
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicInteger connectedPlayers = new AtomicInteger();
    /**
     * 峰值同时在线玩家数。
     * <p>
     * 比"结束时在线"有用得多：结束时所有连接都已经关了，那个数字必然是 0。
     * 而峰值是否达到配置的玩家数，直接说明"有没有玩家因为连不上而掉队"。
     */
    private final AtomicInteger peakConnected = new AtomicInteger();
    private final AtomicLong totalReconnects = new AtomicLong();
    /**
     * 第一个/最后一个玩家登录完成的时刻。用来验证"错峰"真的生效 ——
     * 光看"配置里写了 20ms"不算数，必须看到实测的铺开时间。
     */
    private final AtomicLong firstLoginNanos = new AtomicLong(0);
    private final AtomicLong lastLoginNanos = new AtomicLong(0);

    /**
     * <b>登录在途数上限</b>（{@code maxConcurrentLogins}，0 = 不限）。
     * <p>
     * 与 {@code loginStaggerMs} 的分工：<b>错峰管起点间隔，这个管同时最多几个在途</b>。
     * 两者缺一不可 —— 单次登录要 1~2 秒，光错峰挡不住瞬时并发（实测 100ms 错峰跑
     * 100 个玩家仍有约 20 个登录在途，服务端登录限流直接打满）。
     * <p>
     * 只覆盖<b>建连 + 登录</b>这一段，<b>不</b>覆盖登录失败后的退避等待 ——
     * 否则一个在等冷却期的玩家会一直占着名额，把后面所有玩家都堵死。
     * 互斥关系：它限制的是"进登录段"的并发，与 {@link #pool} 的取号互不相干。
     */
    private Semaphore loginPermits;

    /**
     * 账号池（{@code accountPoolFile} 配置了才有）；{@code null} = 每轮新建账号名。
     * <p>
     * 生命周期是<b>一轮压测</b>（{@link #run} 开、收尾关），不是整个进程 ——
     * 扫描（{@code --sweep}）的每一档各自开关一次，档与档之间靠
     * {@code accountCooldownMs} 决定能不能复用上一档的号。
     */
    private AccountPool pool;

    private TransportFactory transportFactory;
    private ExecutorService executor;
    private volatile Instant startedAt;
    /**
     * 稳态窗口起点（墙钟）。= {@code startedAt + config.rampUp()}，<b>不</b>等于"实际睡醒的时刻"。
     * <p>
     * 为什么用"算出来的"而不是"睡醒时读的 Instant"：窗口长度要由配置决定，
     * 否则 {@code Thread.sleep} 的调度误差（毫秒级）会变成窗口长度的一部分 ——
     * 表现是同一份配置每轮的"吞吐"都会抖一点，而那不是被测对象在抖。
     */
    private volatile Instant steadyStartedAt;

    /**
     * 稳态窗口起点的 {@code System.nanoTime()}。玩家用它判断"这条请求算爬坡段还是稳态段"。
     * <p>
     * 在<b>开跑之前</b>一次算好并下发给每个玩家，中途不再改 —— 于是玩家侧的分段判定
     * 只是"和自己线程里的一个 long 比大小"，没有跨线程写、也没有锁。
     */
    private long steadyFromNanos;

    /** 稳态窗口开始那一刻的计数快照；用它和结束时相减得到稳态段的量。 */
    private FleetMetrics.Counters rampUpEndCounters;

    /** 稳态窗口开始时已经上线的玩家数（爬坡段跑得好不好，看这个数最直接）。 */
    private int connectedAtSteadyStart;

    /**
     * @param config 本轮配置
     * @param codec  业务编解码
     * @param script 这一轮玩家要跑的脚本。<b>由调用方（{@code FleetMain}）显式传入</b>，
     *               而不是在这里查 {@link Scripts}：注册表查找是"组合"这一步的事，
     *               放在引擎里会让"这一轮压的是什么"在构造时不可见，
     *               也让引擎对注册表的装载顺序产生隐含依赖（忘了 install 就在这里炸）。
     */
    public PlayerFleet(FleetConfig config, PbCodec codec, PlayerScript script) {
        this.config = config;
        this.codec = codec;
        this.script = script;
    }

    public FleetMetrics metrics() {
        return metrics;
    }

    public FleetConfig config() {
        return config;
    }

    /**
     * 已成功登录并保持着的玩家数（压测中途读，用来做进度输出）。
     */
    public int connectedPlayers() {
        return connectedPlayers.get();
    }

    /**
     * 峰值同时在线玩家数。
     */
    public int peakConnectedPlayers() {
        return peakConnected.get();
    }

    /**
     * 跑一轮压测并返回结果。
     *
     * @param runTag 本轮标记，会写进账号名（必须每轮不同，见 {@link FleetConfig#accountOf}）
     */
    public FleetRun run(String runTag) throws Exception {
        URI target = TransportSelector.parseUri(config.targetUri());
        transportFactory = TransportSelector.create(config.transport(), target, config.ioThreads(),
                config.loginTimeout());
        // 登录在途上限（0 = 不限）。这里 new 一个 Semaphore 而不是复用成员：
        // 一轮压测用完就该退化成"全放行"，否则第二次 run() 会拿到被上一轮耗光的名额。
        loginPermits = config.maxConcurrentLogins() > 0
                ? new Semaphore(config.maxConcurrentLogins(), true)
                : null;
        pool = config.usesAccountPool() ? AccountPool.open(config.accountPoolFile()) : null;
        if (pool != null && pool.size() < config.players()) {
            // 号不够是配置问题，而且是<b>确定性</b>的：等下去也不会变出号来。
            // 必须在建第一条连接之前就炸，否则跑到一半才发现一半玩家没号，
            // 报告上是一堆含糊的"登录失败"，看不出根因。
            int shortBy = config.players() - pool.size();
            IllegalStateException e = new IllegalStateException("账号池不够用：" + config.accountPoolFile()
                    + " 里只有 " + pool.size() + " 个号，本轮需要 " + config.players() + " 个（还差 " + shortBy + "）。"
                    + "先跑一次 --provision=" + config.players() + "，或把 accountCooldownMs 调小以便复用");
            closeQuietly();
            throw e;
        }

        // 登录错峰的"发令枪"：每 loginStaggerMs 放行一个玩家。
        // 用虚拟线程承载玩家的同时用一个平台线程做节拍器，节拍精度要求很低（毫秒级无妨）。
        final Object pacerLock = new Object();
        final AtomicLong pacerDeadline = new AtomicLong(System.nanoTime());

        executor = config.threads() > 0
                ? Executors.newFixedThreadPool(config.threads())
                : Executors.newVirtualThreadPerTaskExecutor();

        startedAt = Instant.now();
        // 分段边界：爬坡段 = [启动, 启动+rampUp)，稳态段 = [启动+rampUp, 收尾)。
        // 一次算好，玩家侧只做"比大小"，见 steadyFromNanos 的说明。
        steadyStartedAt = startedAt.plus(config.rampUp());
        steadyFromNanos = System.nanoTime() + config.rampUp().toNanos();
        metrics.markSteadyFrom(steadyFromNanos);
        final CountDownLatch done = new CountDownLatch(config.players());

        // 开跑前告诉脚本"这一轮多少人"：多玩家交互的编排要据此分组，并说清有没有不完整的组。
        // 放在这里（而不是每个玩家各自调用）是因为它是<b>每轮一次</b>的事实，
        // 让每个玩家各调一次会变成"被调用 N 次"，而实现方很容易写成累加 —— 那就错了。
        script.onRunStarted(config.players());

        for (int index = 0; index < config.players(); index++) {
            final int playerIndex = index;
            executor.execute(() -> {
                try {
                    pace(pacerLock, pacerDeadline, playerIndex);
                    runOnePlayer(runTag, playerIndex);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }

        awaitRampUp();

        awaitStopSignal(done);
        // 窗口终点必须在这里取，<b>不能</b>用收尾之后的时刻：
        // 下面那句 done.await(30s) 是"等在途玩家收工"的等待（最多 30s），它不属于负载窗口。
        // 把它算进稳态段会让两个数同时错：吞吐被摊薄（实测 128 档 8021 请求 / 60s = 133，
        // 而真实窗口是 30s → 267），且 steadyStateReached() 永远为真 ——
        // "时长没跑满"这条判据就彻底失效了。
        Instant windowEndedAt = Instant.now();

        boolean finished = done.await(30, TimeUnit.SECONDS);
        int stillRunning = (int) done.getCount();
        Instant endedAt = Instant.now();
        mergePlayerLatency();
        closeQuietly();
        return new FleetRun(config, script, metrics, Duration.between(startedAt, endedAt),
                config.rampUp(), Duration.between(steadyStartedAt, windowEndedAt), rampUpEndCounters,
                connectedAtSteadyStart, config.players(), peakConnected.get(), stillRunning, finished);
    }

    /**
     * 等爬坡段结束（到 {@link #steadyStartedAt}），并在边界上取一次计数快照。
     * <p>
     * 边界之后<b>不</b>阻断任何东西：还在登录的玩家继续登录、已经在跑的玩家继续发请求。
     * 这正是要测的场景 —— 真实线上就是"新人在登录"与"老人在打业务"同时发生。
     * 把后登录的玩家排除在稳态段之外会得到一个现实里不存在的干净窗口。
     * <p>
     * 快照必须在这里取而不是"结束时回算"：计数器是累加的，只有"此刻的值"才能把
     * 爬坡段的量和稳态段的量分开。
     */
    private void awaitRampUp() throws InterruptedException {
        long remaining = steadyFromNanos - System.nanoTime();
        while (remaining > 0) {
            TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(50)));
            remaining = steadyFromNanos - System.nanoTime();
        }
        // 顺序要紧：先记在线数，再取快照。反过来会把"取快照期间刚上线的玩家"算进稳态段，
        // 于是"起点在线数"比"这一轮实际能承载的人数"少一点 —— 两个数会互相矛盾。
        connectedAtSteadyStart = connectedPlayers.get();
        rampUpEndCounters = metrics.counters();
    }

    /**
     * 错峰放行：第 {@code index} 个玩家要等到 {@code index * loginStaggerMs} 之后才开跑。
     * <p>
     * 用统一的截止时间而不是"每个玩家自己 sleep 一段"，这样即使调度有延迟，
     * 第 N 个玩家的开跑时刻也不会累积漂移成 {@code N × 实际调度开销}。
     */
    private void pace(Object lock, AtomicLong nextSlot, int index) throws InterruptedException {
        long staggerMs = config.loginStaggerMs();
        if (staggerMs <= 0) {
            return;
        }
        long targetNanos;
        synchronized (lock) {
            targetNanos = nextSlot.get();
            nextSlot.addAndGet(TimeUnit.MILLISECONDS.toNanos(staggerMs));
        }
        long waitNanos = targetNanos - System.nanoTime();
        if (waitNanos > 0) {
            TimeUnit.NANOSECONDS.sleep(waitNanos);
        }
    }

    /**
     * 等到时长到、或所有玩家都跑完自己的轮数。
     * <p>
     * 用"时长"作为主控，但也要能提前结束：{@code iterationsPerPlayer > 0} 时每个玩家
     * 跑满轮数就自己收工，全部收工时就不必再空等到时长。
     * <p>
     * 这里刻意<b>不</b>用"任何一个玩家跑完就停"：那会让先跑完的玩家把其它玩家一起带走，
     * 结果是"跑得最快的那个玩家决定所有玩家的样本量"，分位数会被跑得少的玩家带偏。
     */
    private void awaitStopSignal(CountDownLatch done) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(config.duration().toMillis());
        while (!stopped.get()) {
            long remainNanos = deadline - System.nanoTime();
            if (remainNanos <= 0) {
                return;
            }
            long sliceMillis = Math.min(100, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remainNanos)));
            if (done.await(sliceMillis, TimeUnit.MILLISECONDS)) {
                return;   // 全部玩家自己收工了
            }
        }
    }

    private void runOnePlayer(String runTag, int index) {
        VirtualPlayer player = null;
        boolean counted = false;
        String account = null;
        try {
            account = acquireAccount(runTag, index);
            if (account == null) {
                // 取不到账号是配置问题（池太小 / 冷却期没过），不是服务端的问题，
                // 但这个玩家确实没登录上 —— 必须进"登录失败"，否则报告会显示一个漂亮的假绿。
                metrics.loginFailed();
                metrics.recordFailureCause("取不到账号：账号池里没有可用号（池 " + config.accountPoolFile()
                        + "，冷却期 " + config.accountCooldownMs() + "ms）。"
                        + "先用 --provision 扩池，或把 accountCooldownMs 调小");
                return;
            }
            player = openPlayer(account, index);
            if (player == null) {
                return;
            }
            counted = true;
            // 上手动作只做一次（例如结义脚本要先建队）。放在 run 循环之前：
            // 它不是"每一轮都该发生的事"，塞进 run() 第二轮就会回"已在队伍中"。
            script.onLoggedIn(player);
            runScriptRounds(player);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            // 单个玩家彻底失败不应带走整场压测：另一个玩家可能只是调度得晚，
            // 或者服务端刚好在他那条连接上抽风。指标里已经记下了失败。
            //
            // 但失败的计数必须只发生一次：发生的那一层已经记过（exchangeRaw 记超时/协议错，
            // exchangeExpect 记业务拒绝，登录路径记 loginsFailed），这里再记一遍就会把同一次失败
            // 算成两次。实测过一次 30 个玩家各 1 次业务拒绝 → 报告里 "业务 30 + 其它失败 30"，
            // 看起来像两类独立问题，其实只有一个。
            // 所以这里只补记没有别处会记的那一类（例如脚本自己抛出的运行时异常）。
            FleetMetrics.FailureKind kind = FleetMetrics.classify(e);
            if (kind == FleetMetrics.FailureKind.OTHER) {
                metrics.failure(kind);
            }
            // 无论哪一类都留一条原因：只有"失败 N 次"没有原因，报告就退化成"不干净，请自查"。
            // 唯独业务拒绝不在这里记：它在发生的现场（exchangeExpect）已经记过一条
            // "去掉账号"的摘要，再记一次完整异常（带账号）会把 20 条去重样本全占满，
            // 结果就是"20 条只差账号的同一句话"，真正要看的 cmd 与返回码反而被挤没了。
            if (kind != FleetMetrics.FailureKind.BUSINESS) {
                metrics.recordFailureCause(e);
            }
            // 这个玩家是有过登录成功的（counted 为 true），现在它不再产生负载了。
            // 单独计数：它会让这一轮的负载不再是配置的量，所以这一轮不能用来谈承载量
            // （见 FleetRun.setupDegraded()）。
            if (counted) {
                metrics.playerAborted();
            }
        } finally {
            if (counted) {
                connectedPlayers.decrementAndGet();
            }
            // 无论成功失败都要归还账号，否则这个号就永久漏掉 ——
            // 池会越用越小，最后表现为"取不到账号"。AccountPool 对没借出过的号会忽略。
            if (account != null && pool != null) {
                pool.release(account, System.currentTimeMillis());
            }
        }
    }
    /**
     * 取一个账号给虚拟玩家。
     * <p>
     * 开了账号池（{@code accountPoolFile}）就从池里取，否则按
     * {@code FleetConfig.accountOf} 每轮拼一个新名 —— 两条路线的差别见那里的说明。
     * 池里暂时没有空闲号时<b>有界等待</b>（最多 {@code accountCooldownMs + 2s}）：
     * 上一档刚归还的号还在冷却期里，等一下就能用；等不到才当失败，
     * 那时的失败原因里会写清"扩池 or 调小冷却期"，而不是一个含糊的登录失败。
     *
     * @return 账号名；等不到可用号时返回 {@code null}
     */
    private String acquireAccount(String runTag, int index) throws InterruptedException {
        if (pool == null) {
            return config.accountOf(index, runTag);
        }
        long deadline = System.currentTimeMillis() + config.accountCooldownMs() + 2_000L;
        Duration cooldown = Duration.ofMillis(config.accountCooldownMs());
        while (!stopped.get()) {
            Optional<String> account = pool.acquire(cooldown, System.currentTimeMillis());
            if (account.isPresent()) {
                return account.get();
            }
            if (System.currentTimeMillis() >= deadline) {
                return null;
            }
            Thread.sleep(100L);
        }
        return null;
    }

    /**
     * 进入登录段前拿一个名额（{@code maxConcurrentLogins=0} 时直接放行）。
     * <p>
     * 必须与 {@link #releaseLoginPermit()} 成对，且<b>只覆盖建连 + 登录</b>，
     * 不覆盖登录失败后的退避等待 —— 否则一个在等冷却期的玩家会一直占着名额，
     * 把后面所有玩家都堵死在登录段门口。
     */
    private void acquireLoginPermit() throws InterruptedException {
        if (loginPermits != null) {
            loginPermits.acquire();
        }
    }

    private void releaseLoginPermit() {
        if (loginPermits != null) {
            loginPermits.release();
        }
    }

    /**
     * 关掉一个没登录成功的玩家的连接。
     * <p>
     * <b>必须关</b>：登录失败时连接还开着，服务端那边的会话（或半截会话）会一直挂着，
     * 于是同一账号的下一次登录被顶下线/被拒（{@code 2006 被抢先登录}）。
     * 这个泄漏是"自我顶号"的成因之一，修复它 + 账号池的冷却期，两个手段缺一不可。
     */
    private static void closePlayerQuietly(VirtualPlayer player) {
        if (player == null) {
            return;
        }
        try {
            player.close();
        } catch (RuntimeException ignored) {
            // 连接已经半死不活时 close 可能抛；不影响指标与判定。
        }
    }

    /**
     * 建连 + 登录，失败时按配置重试。
     *
     * @param account 本玩家使用的账号（由 {@link #acquireAccount} 给出）
     * @param index   舰队内的序号（0 起）；多玩家交互编排靠它分组与分角色
     * @return 就绪的虚拟玩家；彻底失败返回 null
     */
    private VirtualPlayer openPlayer(String account, int index) throws Exception {
        int attempts = 0;
        while (!stopped.get()) {
            attempts++;
            VirtualPlayer player = null;
            boolean loginSent = false;
            acquireLoginPermit();
            try {
                player = new VirtualPlayer(codec, connect(), metrics, account, index,
                        config.zoneId(), config.clientVersion(), config.requestTimeout());
                // 必须在发第一条请求之前：玩家的业务延迟按这条边界分进两份直方图。
                player.markSteadyFrom(steadyFromNanos);
                loginSent = true;
                player.login();
                recordLoginCompletion();
                players.add(player);
                int current = connectedPlayers.incrementAndGet();
                peakConnected.accumulateAndGet(current, Math::max);
                if (attempts > 1) {
                    metrics.reconnect();
                    totalReconnects.incrementAndGet();
                }
                return player;
            } catch (VirtualPlayer.LoginRejectedException e) {
                // 业务拒绝（服已满、版本过旧、账号被占、zoneId 不对）。重试同一个账号不会有不同结果，
                // 立刻重试只会浪费压测时长，还会在服务端日志里刷一堆无用请求。
                //
                // 这里不再调 metrics.loginFailed()：VirtualPlayer.login() 在抛出之前已经记过一次，
                // 再记就是把同一次拒绝算成两次失败 —— 实测把"登录失败"推高到玩家数的两倍，
                // 读报告的人会以为退化程度比实际严重一倍。
                metrics.recordFailureCause(e.summary());
                closePlayerQuietly(player);
                return null;
            } catch (Exception e) {
                closePlayerQuietly(player);
                if (!config.reconnect() || attempts > config.maxReconnectAttempts()) {
                    metrics.loginFailed();
                    metrics.recordFailureCause(e);
                    return null;
                }
                metrics.recordFailureCause(e);
                // 退避分两种，差别很关键（理由见 FleetConfig.loginRetryCooldownMs）：
                //   登录请求真的发出去过 → 服务端可能已经办成了，必须等它把那个半截会话清掉，
                //                        否则立刻重试等于自己把自己顶下线（2006）；
                //   根本没连上（连接被拒等）→ 服务端那边没有任何状态，短退避即可，
                //                            立刻重试只会把还在过载的服务端再撞一次。
                Thread.sleep(loginSent
                        ? config.loginRetryCooldownMs()
                        : Math.min(1000L, 50L * attempts));
            } finally {
                releaseLoginPermit();
            }
        }
        return null;
    }

    private GameServerConnection connect() throws Exception {
        return GameServerConnection.open(transportFactory);
    }

    /**
     * 反复跑脚本，直到时长到或<b>本玩家</b>跑满自己的轮数。
     */
    private void runScriptRounds(VirtualPlayer player) throws Exception {
        long thinkTimeMs = config.thinkTimeMs();
        int maxIterations = config.iterationsPerPlayer();
        int burst = config.burstPerRound();
        int iteration = 0;
        while (!stopped.get() && player.isActive()) {
            iteration++;
            long attemptsBefore = metrics.attempts();
            script.run(player);
            if (burst > 0) {
                // 补在 script.run 之后、收工判定之前：这样最后一轮也会带上突发，
                // 否则 iterations 模式下"每轮 N 条"会少算一次。
                // 补的是什么由脚本自己决定（引擎不认识具体业务），见 PlayerScript#burst。
                script.burst(player, burst);
            }
            if (maxIterations > 0 && iteration >= maxIterations) {
                // 只让本玩家收工，不 set(stopped)：全局停止会让先跑完的玩家
                // 把其它玩家一起带走，那样每个玩家的样本量都不一样，分位数不可比。
                return;
            }
            if (thinkTimeMs > 0) {
                Thread.sleep(thinkTimeMs);
            } else if (metrics.attempts() == attemptsBefore) {
                // 这一轮没有发出任何请求（例如 idle 脚本）。
                // 不空转：纯空转会把 CPU 全吃掉，让压测机上的其它玩家（和它们的测量）失真。
                Thread.sleep(SPIN_GUARD_MILLIS);
            }
            if (durationExceeded()) {
                return;
            }
        }
    }

    /**
     * 空转保护间隔：脚本没发请求时的最小让步时间。
     * <p>
     * 取值不重要，重要的是"不让某个玩家把 CPU 占满"。50ms 对"维持在线"这类语义完全够，
     * 而且它不进入延迟统计（不发请求就没有延迟样本）。
     */
    private static final long SPIN_GUARD_MILLIS = 50;

    private boolean durationExceeded() {
        // 从稳态窗口起点算，不是从进程启动算：分段之后"跑满时长"指的是<b>稳态段</b>跑满。
        // 用启动时刻算的话，爬坡段会把时长提前吃掉 —— 表现是"配置 30s、实际只跑了 17s 就收工"。
        Instant start = steadyStartedAt;
        return start != null && Duration.between(start, Instant.now()).compareTo(config.duration()) >= 0;
    }

    /**
     * 把每个玩家私有的延迟直方图合并进总表。
     * <p>
     * 必须等所有玩家线程都结束之后再合并 —— 中途合并会读到半更新的桶。
     * <p>
     * 每个玩家有<b>两份</b>业务延迟直方图（爬坡段 / 稳态段），分别并进
     * {@code metrics.latency()} 与 {@code metrics.steadyLatency()}。
     * 玩家的登录延迟不在这里并：登录延迟由 {@code FleetMetrics.loginOk} 直接记，
     * 它自己按 {@code markSteadyFrom} 的边界分桶。
     */
    private void mergePlayerLatency() {
        List<VirtualPlayer> snapshot;
        synchronized (players) {
            snapshot = new ArrayList<>(players);
        }
        for (VirtualPlayer player : snapshot) {
            metrics.mergeLatency(player.latency());
            metrics.mergeSteadyLatency(player.steadyLatency());
        }
    }

    /**
     * 记录一次登录完成，用于统计"登录铺开时间"。
     */
    private void recordLoginCompletion() {
        long now = System.nanoTime();
        firstLoginNanos.compareAndSet(0L, now);
        lastLoginNanos.accumulateAndGet(now, Math::max);
    }

    /**
     * 第一个到最后一个玩家登录完成之间隔了多久（毫秒）。
     * <p>
     * 这是"错峰真的生效"的实测证据。0 表示只有一个玩家登录成功、或者全都失败了。
     */
    public long loginSpanMillis() {
        long first = firstLoginNanos.get();
        long last = lastLoginNanos.get();
        if (first == 0L || last <= first) {
            return 0L;
        }
        return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(last - first);
    }

    /**
     * 请求停止。跑满时长后由外部调用（或由达到次数上限的玩家触发）。
     */
    public void stop() {
        stopped.set(true);
    }

    private void closeQuietly() {
        for (VirtualPlayer player : new ArrayList<>(players)) {
            try {
                player.close();
            } catch (RuntimeException ignored) {
                // 关闭失败不影响已经采集到的指标。
            }
        }
        if (executor != null) {
            executor.shutdownNow();
        }
        if (transportFactory != null) {
            transportFactory.close();
        }
        // 账号池必须收尾：还有号没归还时，AccountPool.close() 会把它们记成"刚刚用过"，
        // 让冷却期把它们挡住 —— 也就是"宁可这一轮少一个号，也不要下一轮被顶号污染"。
        if (pool != null) {
            pool.close();
            pool = null;
        }
    }

    @Override
    public void close() {
        stop();
        closeQuietly();
    }
}
