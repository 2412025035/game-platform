package com.zyd.game.windowbench.fleet;

import java.time.Duration;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 一次压测运行里，全部虚拟玩家共享的计数与延迟采集。
 * <p>
 * 采集路径上<b>没有锁</b>：计数用 {@link LongAdder}（并发自增比 {@code AtomicLong} 快得多，
 * 代价只是读的时候稍微贵一点 —— 而读只在结束时发生），延迟用每个玩家自己的
 * {@link LatencyHistogram} 最后合并。
 * <p>
 * 这条约束是刻意的：压测端自己的开销会直接变成"被测对象"的一部分。如果每记录一次延迟就
 * 争一次锁，几千个虚拟玩家会把大量时间花在锁上，测出来的吞吐是压测端的锁吞吐，不是服务端的。
 * <p>
 * <b>唯一的例外是登录</b>（{@link #loginOk}）：登录延迟是全舰队唯一"多个玩家线程直接写同一份
 * 直方图"的路径，必须串行化，理由与代价见 {@link #loginLock}。
 */
public final class FleetMetrics {

    /**
     * 失败原因分类。
     * <p>
     * 必须分类而不是只算一个"失败数"：超时说明"服务端处理不过来或 cmd 写错"，
     * 连接断开说明"服务端主动断了或被限流"，业务返回非成功码说明"业务逻辑拒绝了"。
     * 这三种原因的处理方式完全不同，混成一个数字等于没测。
     */
    public enum FailureKind {
        /** 等待响应超时：服务端没回或回得太慢。 */
        TIMEOUT,
        /** 连接已不可用：对端断开、被踢、或本端已关闭。 */
        DISCONNECTED,
        /** 应答解析失败：协议或字段对不上。 */
        PROTOCOL,
        /** 业务返回了非成功码。 */
        BUSINESS,
        /** 压测端自身的其它异常。 */
        OTHER
    }

    private final LongAdder attempts = new LongAdder();
    private final LongAdder successes = new LongAdder();
    private final LongAdder timeouts = new LongAdder();
    private final LongAdder disconnects = new LongAdder();
    private final LongAdder protocolErrors = new LongAdder();
    private final LongAdder businessErrors = new LongAdder();
    private final LongAdder otherErrors = new LongAdder();
    private final LongAdder loginsOk = new LongAdder();
    private final LongAdder loginsFailed = new LongAdder();
    /**
     * 在建连/重试阶段就放弃的玩家数（还没走到登录请求）。
     * <p>
     * 与 {@link #loginsFailed()} 分开是必须的：登录失败是"服务端收到了请求但拒绝了"，
     * 放弃是"根本没连上"。两者的排查方向完全相反（业务配置 vs 网络/端口），
     * 混成一个数字会让人往错的方向查。
     */
    private final LongAdder abandonedPlayers = new LongAdder();
    /** 已登录成功、但脚本中途抛错退出的玩家数（业务拒绝/脚本异常）。 */
    private final LongAdder abortedPlayers = new LongAdder();
    private final LongAdder reconnects = new LongAdder();
    private final LongAdder bytesSent = new LongAdder();
    private final LongAdder bytesReceived = new LongAdder();

    /**
     * 失败原因样本（有上限）。
     * <p>
     * 为什么必须记：只有"失败 N 次"而没有原因，等于没有信息 —— 压测报告会变成
     * "不干净，请自查"。而且失败原因往往只有少数几种（端口错、业务码拒绝、协议不匹配），
     * 记前若干条加上去重就够定位了。限量是为了防止一次几十万次失败把内存吃满。
     */
    private static final int MAX_FAILURE_SAMPLES = 20;
    private final java.util.Set<String> failureSamples = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final AtomicInteger failureSampleCount = new AtomicInteger();

    /**
     * 爬坡段（启动 → 稳态窗口开始）的<b>业务</b>延迟。
     * <p>
     * 只装"边界之前"的样本：边界之后 VirtualPlayer 会改写它自己的
     * {@code steadyLatency}，结束时由 {@link PlayerFleet} 分别并进两份直方图。
     */
    private final LatencyHistogram latency = new LatencyHistogram();
    private final LatencyHistogram loginLatency = new LatencyHistogram();

    /** 稳态段（稳态窗口开始 → 收尾）的业务延迟。与 {@link #latency} 的分界见 {@link #steadyFromNanos}。 */
    private final LatencyHistogram steadyLatency = new LatencyHistogram();
    /** 稳态段内的登录延迟（稳态窗口里"新人在登录"的那部分）。 */
    private final LatencyHistogram steadyLoginLatency = new LatencyHistogram();

    /**
     * 稳态窗口起点的 {@code System.nanoTime()}；{@code 0} = 还没设置。
     * <p>
     * 为什么用"时刻"而不是"标志位"：登录延迟是在本类里直接记的（{@link #loginOk}），
     * 而记的时候可能已经跨过了边界 —— 用时刻比一下才知道该进哪一份直方图。
     * 业务延迟不在这里分（它在每个玩家自己的直方图里分），原因见 {@link #mergeLatency}。
     */
    private volatile long steadyFromNanos;

    /**
     * 登录样本的互斥锁（<b>本类唯一的锁</b>）。
     * <p>
     * <b>为什么这里必须有锁</b>：{@link LatencyHistogram} 是"线程私有 + 最后合并"的设计
     * （见它的类注释），{@code record} 里的 {@code counts[i]++} / {@code total++} 都不是原子的。
     * 而登录延迟是全舰队<b>唯一</b>在多个玩家线程里直接写同一份直方图的路径（业务延迟各写各的，
     * 结束时才合并）。不加锁的表现是<b>样本丢失</b>：实测（2026-10-19，10 玩家 idle 脚本，
     * 全量构建时机器较忙）{@code loginsOk=10} 但登录直方图只有 9 个样本，
     * {@code PlayerFleetTest.idleScriptShouldHoldConnectionsWithoutSpinning} 因此偶发失败
     * （单独跑该用例 3/3 通过 —— 竞态只在并发登录时出现）。
     * <p>
     * <b>代价可忽略</b>：登录每个玩家只发生一次（整场 10~1000 次），不在热路径上。
     * 用 {@link ReentrantLock} 而不是 {@code synchronized} 是本模块的约定
     * （见仓库 {@code .github/copilot-instructions.md} §二）。
     */
    private final ReentrantLock loginLock = new ReentrantLock();

    /**
     * 记一次<b>业务</b>请求的发出（在发出去之前调用，这样超时也能被算进总数）。
     * <p>
     * 登录<b>不算</b>在这里：登录有独立的计数与延迟统计。
     * 混在一起会让 {@code idle} 脚本的"吞吐"看起来不是 0，也会把最重的那次请求
     * （登录）的延迟掺进业务延迟的分位数里，两边都看不清。
     */
    public void attempt(long requestBytes) {
        attempts.increment();
        bytesSent.add(requestBytes);
    }

    public void success(long responseBytes, long micros) {
        successes.increment();
        bytesReceived.add(responseBytes);
        // 刻意不往共享直方图里写：它是非线程安全的，加锁又会把测量本身变成瓶颈。
        // 每个虚拟玩家写自己的直方图（线程私有），结束时由 FleetMetrics.mergeLatency 合并。
    }

    /**
     * 登录请求发出（只累计字节数，不计入业务吞吐）。
     */
    public void loginAttempt(long requestBytes) {
        bytesSent.add(requestBytes);
    }

    public void failure(FailureKind kind) {
        switch (kind) {
            case TIMEOUT:
                timeouts.increment();
                break;
            case DISCONNECTED:
                disconnects.increment();
                break;
            case PROTOCOL:
                protocolErrors.increment();
                break;
            case BUSINESS:
                businessErrors.increment();
                break;
            default:
                otherErrors.increment();
                break;
        }
    }

    /**
     * 登录成功：记延迟，并把响应字节数计入下行。
     * <p>
     * 全程持 {@link #loginLock}：登录延迟是唯一"多线程写同一份直方图"的路径，
     * 不串行化会丢样本（理由与实测见 {@link #loginLock}）。
     */
    public void loginOk(long micros, long responseBytes) {
        loginLock.lock();
        try {
            loginsOk.increment();
            loginHistogramFor(System.nanoTime()).record(micros);
            bytesReceived.add(responseBytes);
        } finally {
            loginLock.unlock();
        }
    }

    /**
     * 设置稳态窗口的起点时刻（{@code System.nanoTime()} 基准），之后到达的登录样本计入稳态段。
     * <p>
     * 由 {@link PlayerFleet} 在<b>开跑之前</b>调用一次。刻意不提供"取消分段"的入口：
     * 分段边界是一轮压测的属性，一轮结束就该换新的 metrics。
     *
     * @param nanoTime 稳态窗口起点；0 表示不分段（全部样本算爬坡段）
     */
    public void markSteadyFrom(long nanoTime) {
        this.steadyFromNanos = nanoTime;
    }

    private LatencyHistogram loginHistogramFor(long nowNanos) {
        long from = steadyFromNanos;
        return from != 0 && nowNanos >= from ? steadyLoginLatency : loginLatency;
    }

    public void loginFailed() {
        loginsFailed.increment();
    }

    /**
     * 记一个"还没走到登录请求就放弃"的玩家（建连失败且重试耗尽）。
     */
    public void abandonedPlayer() {
        abandonedPlayers.increment();
    }

    /**
     * 记一个"已经登录成功、但脚本中途抛错退出"的玩家。
     * <p>
     * 与 {@link #abandonedPlayers()} 分开：那个是"根本没连上"（查端口/网络），
     * 这个是"连上了、跑着跑着不干了"（查脚本与业务前提，例如该业务在本服是否开放）。
     * 与"超时/断连"也不同：服务端没有任何异常，是压测端这一轮不再产生负载了。
     * <p>
     * 为什么要单独计数：它会让这一轮的负载不再是配置的量，
     * 于是"这个玩家数承载得住"的结论不成立（见 {@link FleetRun#setupDegraded()}）。
     */
    public void playerAborted() {
        abortedPlayers.increment();
    }

    /**
     * 记录一条失败原因（去重、有上限）。
     * <p>
     * 这是压测工程最容易被忽略、代价却最大的一环：只有"失败 N 次"而没有原因，
     * 报告就变成"不干净，请自查"。而失败原因通常只有少数几种（端口错、zoneId 不匹配、
     * 业务码拒绝、协议对不上），记前若干条去重样本就能直接定位。
     * 有上限是为了防止几十万次失败把内存吃满。
     */
    public void recordFailureCause(Throwable cause) {
        if (cause == null || failureSampleCount.get() >= MAX_FAILURE_SAMPLES) {
            return;
        }
        String key = normalizeForDedup(describe(cause));
        if (failureSamples.add(key)) {
            failureSampleCount.incrementAndGet();
        }
    }

    /**
     * 直接记一条原因文本（用于非异常的场景，例如登录被业务拒绝）。
     */
    public void recordFailureCause(String cause) {
        if (cause == null || failureSampleCount.get() >= MAX_FAILURE_SAMPLES) {
            return;
        }
        if (failureSamples.add(normalizeForDedup(cause))) {
            failureSampleCount.incrementAndGet();
        }
    }

    /**
     * 把原因文本规范化成"跨玩家稳定"的去重键。
     * <p>
     * <b>为什么需要这一步（2026-09-29 实测）</b>：去重键就是原因文本，而脚本抛的异常
     * 常会顺手带上账号便于定位（例如 {@code account=swpk2-0929134448-000001}）。
     * 账号每个玩家都不同 → 每个玩家都算一条新原因 → 报告里刷出 20 条一模一样的行，
     * 而真正要看的"是哪个 cmd / 哪个返回码 / 哪种成因"反而被淹没。
     * 实测：{@code sworn-write} 20 玩家一轮，同一成因（建队后一直回 {@code 176005}）
     * 被记成 20 条。
     * <p>
     * 治本的做法是脚本<b>不要把易变数据写进异常消息</b>（账号应该进日志，那里逐玩家可见），
     * 这里再兜一层是为了让"报告可读"这件事不依赖每个脚本作者都记得那条约定。
     * 反过来做（只在脚本侧修）会让下一个人重新踩一遍。
     *
     * @param key 原始原因文本
     * @return 把易变字段替换成固定占位符后的键
     */
    static String normalizeForDedup(String key) {
        if (key == null) {
            return null;
        }
        // account=<非空白> 与 userId=<数字> 都是"每个玩家不同"的字段，替换成占位符。
        // 占位符保留字段名（而不是整段删掉），这样报告里仍能看出"原消息里带过账号"。
        return key.replaceAll("(account|userId)=[^\\s,，;；)）]+", "$1=<省略>");
    }

    /**
     * 把异常压成一行"类型: 消息"，去掉栈。
     * <p>
     * 去掉栈是刻意的：报告要能一眼看懂；栈在 report.txt 里已经全了。
     * 同时把 cause 链拼进来 —— 很多真实原因（例如 Netty 的 ConnectException）
     * 都藏在包装异常的 cause 里。
     */
    private static String describe(Throwable cause) {
        StringBuilder sb = new StringBuilder();
        for (Throwable t = cause; t != null; t = t.getCause()) {
            if (sb.length() > 0) {
                sb.append(" ← ");
            }
            sb.append(t.getClass().getSimpleName());
            if (t.getMessage() != null && !t.getMessage().isBlank()) {
                sb.append(": ").append(t.getMessage().length() > 200
                        ? t.getMessage().substring(0, 200) + "…" : t.getMessage());
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return sb.toString();
    }

    /**
     * 去重后的失败原因样本（按出现顺序）。
     */
    public java.util.List<String> failureSamples() {
        return new java.util.ArrayList<>(failureSamples);
    }

    public void reconnect() {
        reconnects.increment();
    }

    /**
     * 把某个虚拟玩家的<b>爬坡段</b>延迟直方图并进来。压测结束时调用一次。
     */
    public void mergeLatency(LatencyHistogram playerLatency) {
        latency.merge(playerLatency);
    }

    /**
     * 把某个虚拟玩家的<b>稳态段</b>延迟直方图并进来。压测结束时调用一次。
     * <p>
     * 与 {@link #mergeLatency} 分开调用是刻意的：玩家自己按时刻把样本分进两份直方图
     * （{@code VirtualPlayer.markSteadyFrom}），所以这里拿到的是两份已经分好的样本，
     * <b>不需要</b>对合并后的直方图做差值 —— 直方图求差要重建桶数组，而最大值那一项
     * 根本没法从"两个最大值"里反推出来。
     */
    public void mergeSteadyLatency(LatencyHistogram playerSteadyLatency) {
        steadyLatency.merge(playerSteadyLatency);
    }

    public long attempts() {
        return attempts.sum();
    }

    public long successes() {
        return successes.sum();
    }

    public long failures() {
        return timeouts.sum() + disconnects.sum() + protocolErrors.sum() + businessErrors.sum() + otherErrors.sum();
    }

    public long timeouts() {
        return timeouts.sum();
    }

    public long disconnects() {
        return disconnects.sum();
    }

    public long protocolErrors() {
        return protocolErrors.sum();
    }

    public long businessErrors() {
        return businessErrors.sum();
    }

    public long otherErrors() {
        return otherErrors.sum();
    }

    public long loginsOk() {
        return loginsOk.sum();
    }

    public long loginsFailed() {
        return loginsFailed.sum();
    }

    /**
     * 建连阶段就放弃的玩家数（还没发出登录请求）。
     * <p>
     * 与 {@link #loginsFailed()} 分开：前者是"根本没连上"（查端口/网络/防火墙），
     * 后者是"服务端收到了但拒绝"（查 zoneId/账号/版本）。排查方向正好相反。
     */
    public long abandonedPlayers() {
        return abandonedPlayers.sum();
    }

    /**
     * 已登录成功、但脚本中途抛错退出的玩家数（业务拒绝、脚本异常）。
     */
    public long abortedPlayers() {
        return abortedPlayers.sum();
    }

    public long reconnects() {
        return reconnects.sum();
    }

    public long bytesSent() {
        return bytesSent.sum();
    }

    public long bytesReceived() {
        return bytesReceived.sum();
    }

    public LatencyHistogram latency() {
        return latency;
    }

    public LatencyHistogram loginLatency() {
        return loginLatency;
    }

    /** 稳态段的业务延迟直方图。 */
    public LatencyHistogram steadyLatency() {
        return steadyLatency;
    }

    /** 稳态段内的登录延迟直方图。 */
    public LatencyHistogram steadyLoginLatency() {
        return steadyLoginLatency;
    }

    /**
     * 当前计数快照。配合 {@link Segment#between} 用来算"某一段窗口内"的量。
     * <p>
     * 为什么用快照相减而不是每段各自一套计数器：计数器在采集路径上是热路径
     * （{@link LongAdder} 的加和是几十纳秒级），让每个玩家每次请求都去判断"现在属于哪一段"
     * 会把测量开销塞进被测路径。快照相减把这段开销挪到了窗口边界上，只发生两次。
     */
    public Counters counters() {
        return new Counters(attempts.sum(), successes.sum(), timeouts.sum(), disconnects.sum(),
                protocolErrors.sum(), businessErrors.sum(), otherErrors.sum(),
                loginsOk.sum(), loginsFailed.sum(), bytesSent.sum(), bytesReceived.sum());
    }

    /**
     * 计数快照（纯标量）。
     * <p>
     * 刻意<b>不含</b>延迟直方图：业务延迟是每个玩家线程私有的，中途合并会读到半更新的桶
     * （见 {@link #mergeLatency}），所以延迟按段各自维护，不走差值。
     *
     * @param attempts       发出的业务请求数
     * @param successes      收到成功响应的请求数（含被业务码拒绝的那些）
     * @param timeouts       超时数
     * @param disconnects    断连数
     * @param protocolErrors 协议错数
     * @param businessErrors 业务码被拒数
     * @param otherErrors    其它失败数
     * @param loginsOk       登录成功数
     * @param loginsFailed   登录被拒数
     * @param bytesSent      上行字节
     * @param bytesReceived  下行字节
     */
    public record Counters(long attempts, long successes, long timeouts, long disconnects,
                           long protocolErrors, long businessErrors, long otherErrors,
                           long loginsOk, long loginsFailed, long bytesSent, long bytesReceived) {

        /** 全零快照：用来表示"窗口起点 = 进程启动"。 */
        public static Counters zero() {
            return new Counters(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
        }

        /** 本快照相对 {@code before} 的增量。 */
        public Counters since(Counters before) {
            return new Counters(attempts - before.attempts, successes - before.successes,
                    timeouts - before.timeouts, disconnects - before.disconnects,
                    protocolErrors - before.protocolErrors, businessErrors - before.businessErrors,
                    otherErrors - before.otherErrors, loginsOk - before.loginsOk,
                    loginsFailed - before.loginsFailed, bytesSent - before.bytesSent,
                    bytesReceived - before.bytesReceived);
        }
    }

    /**
     * 一段窗口内的读数：计数（由两次快照相减得到）+ 该段自己的延迟直方图。
     * <p>
     * 它是报告里"爬坡段 / 稳态段"两行数字的来源。比率类方法的定义与
     * {@link FleetMetrics} 上的同名方法<b>逐字一致</b> —— 两边不一致的话，
     * 同一份报告里"总成功率"和"稳态成功率"就再也对不上了。
     * <p>
     * <b>边界上有在途请求时，两段的计数会各偏一点</b>：{@code attempts} 与 {@code successes}
     * 是两个独立的 {@link LongAdder}，而 {@link #counters()} 不是原子快照 ——
     * 一条"边界前发出、边界后收到响应"的请求，它的 attempt 落在爬坡段、success 落在稳态段。
     * 实测 60 玩家档：稳态段"请求 8390 / 成功 8392"，差的 2 就是跨边界的那 2 条在途请求。
     * 所以<b>段内</b>成功率可能略大于 100%（或略小于），这是分段的边界效应，不是统计缺陷；
     * <b>全程</b>口径不受影响（那 2 条在全程里 attempt 与 success 都在）。
     * 报告里遇到这种情况会就地打一行说明，避免读者把它当成计数错。
     */
    public static final class Segment {

        private final Counters counters;
        private final LatencyHistogram latency;
        private final LatencyHistogram loginLatency;

        Segment(Counters counters, LatencyHistogram latency, LatencyHistogram loginLatency) {
            this.counters = counters;
            this.latency = latency;
            this.loginLatency = loginLatency;
        }

        /**
         * 拼出一段窗口的读数。
         *
         * @param from         窗口起点快照
         * @param to           窗口终点快照
         * @param latency      该段的业务延迟直方图（<b>已经只含本段样本</b>）
         * @param loginLatency 该段的登录延迟直方图
         */
        public static Segment between(Counters from, Counters to,
                                     LatencyHistogram latency, LatencyHistogram loginLatency) {
            return new Segment(to.since(from), latency, loginLatency);
        }

        public long attempts() {
            return counters.attempts();
        }

        public long successes() {
            return counters.successes();
        }

        public long failures() {
            return counters.timeouts() + counters.disconnects() + counters.protocolErrors()
                    + counters.businessErrors() + counters.otherErrors();
        }

        public long timeouts() {
            return counters.timeouts();
        }

        public long disconnects() {
            return counters.disconnects();
        }

        public long protocolErrors() {
            return counters.protocolErrors();
        }

        public long businessErrors() {
            return counters.businessErrors();
        }

        public long otherErrors() {
            return counters.otherErrors();
        }

        public long loginsOk() {
            return counters.loginsOk();
        }

        public long loginsFailed() {
            return counters.loginsFailed();
        }

        public long bytesSent() {
            return counters.bytesSent();
        }

        public long bytesReceived() {
            return counters.bytesReceived();
        }

        public LatencyHistogram latency() {
            return latency;
        }

        public LatencyHistogram loginLatency() {
            return loginLatency;
        }

        /** 与 {@link FleetMetrics#transportSuccessRate()} 同定义，只是分母换成这一段的请求数。 */
        public double transportSuccessRate() {
            return counters.attempts() == 0 ? 0.0 : (double) counters.successes() / counters.attempts();
        }

        /** 与 {@link FleetMetrics#businessSuccessRate()} 同定义。 */
        public double businessSuccessRate() {
            long total = counters.attempts();
            if (total == 0) {
                return 0.0;
            }
            long accepted = total - failures();
            return accepted <= 0 ? 0.0 : (double) accepted / total;
        }

        /** 本段的吞吐（请求/秒）。 */
        public double throughput(Duration window) {
            double seconds = window.toNanos() / 1_000_000_000.0;
            return seconds <= 0 ? 0.0 : counters.attempts() / seconds;
        }
    }

    /**
     * <b>传输</b>成功率。分母是"尝试发出的请求数"，不是"成功的那个数" —— 否则永远是 100%。
     * <p>
     * 为什么单列一个"传输"成功率：{@code successes} 记的是"收到了成功响应"，
     * 而业务返回码是在 {@code exchangeExpect} 里才校验的 —— 也就是
     * <b>业务被拒的请求也会被算进 {@code successes}</b>。
     * 于是"成功率"和"业务拒绝数"可以同时是 100% 和 100（实测出现过这个自相矛盾的报告），
     * 读的人会得出"一切正常"的错误结论。
     * <p>
     * 判承载量要看 {@link #businessSuccessRate()}：它把业务拒绝也算成失败。
     */
    public double transportSuccessRate() {
        long total = attempts.sum();
        return total == 0 ? 0.0 : (double) successes.sum() / total;
    }

    /**
     * <b>业务</b>成功率：分母是尝试发出的请求数，分子是"业务码被接受"的请求数。
     * <p>
     * 这是"能不能承载"该看的那个数：业务码被拒说明这一轮负载根本没成立
     * （业务未开放、前置条件不满足），而传输成功率高只是说明网络与编解码没问题。
     * <p>
     * 与 {@link #transportSuccessRate()} 的差就是被业务码拒绝的那部分。
     * 注意分母用的是 {@code attempts}（发出数）而不是 {@code successes}，
     * 所以超时/断连/协议错的请求也计在分母里、且不算成功 —— 这正是想要的语义。
     */
    public double businessSuccessRate() {
        long total = attempts.sum();
        if (total == 0) {
            return 0.0;
        }
        long accepted = total - failures();
        return accepted <= 0 ? 0.0 : (double) accepted / total;
    }

    /**
     * 吞吐（请求/秒）。
     */
    public double throughput(Duration elapsed) {
        double seconds = elapsed.toNanos() / 1_000_000_000.0;
        return seconds <= 0 ? 0.0 : attempts.sum() / seconds;
    }

    /**
     * 按异常类型把失败归类。集中在一处，避免每个调用点各自判断导致口径不一致。
     */
    public static FailureKind classify(Throwable cause) {
        if (cause instanceof TimeoutException) {
            return FailureKind.TIMEOUT;
        }
        for (Throwable t = cause; t != null; t = t.getCause()) {
            if (t instanceof TimeoutException) {
                return FailureKind.TIMEOUT;
            }
            if (t instanceof com.google.protobuf.InvalidProtocolBufferException) {
                return FailureKind.PROTOCOL;
            }
            // 业务拒绝必须归到业务类，不能落到 OTHER：
            // 它的处理方向（看业务配置/账号数据）和"未知失败"（看压测端 bug）完全不同。
            if (t instanceof VirtualPlayer.BusinessRejectedException
                    || t instanceof VirtualPlayer.LoginRejectedException) {
                return FailureKind.BUSINESS;
            }
            if (t instanceof java.io.IOException || t instanceof IllegalStateException) {
                return FailureKind.DISCONNECTED;
            }
        }
        return FailureKind.OTHER;
    }
}
