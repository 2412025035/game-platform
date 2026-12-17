package com.zyd.game.gameserver.monitor;

import com.zyd.game.engine.api.metrics.EngineMetrics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * <b>{@link EngineMetrics} 的生产实现</b>：把引擎帧/会话/压缩回调接进 Micrometer。
 *
 * <h2>为什么需要它</h2>
 * 引擎只依赖 {@code engine-api} 的契约，未注册实现时是 {@link EngineMetrics#NOOP}。
 * 在本类之前，生产进程从未注册过实现 —— 帧、会话、压缩指标只存在于 demo 与压测探针里。
 * 本类由 {@link MetricsRuntime} 在启动时构造并通过 {@code GameServerEngine#setMetrics} 注册。
 *
 * <h2>热路径约束</h2>
 * 回调运行在 Netty EventLoop / 请求分发线程上。按 {@code msgType} 缓存
 * {@link MsgTypeMetrics}，首次遇到时才拼接标签并注册 Meter；之后每次调用只有一次
 * {@link ConcurrentHashMap#get}（最多 256 个键）与一次原子加法。
 * <b>不做 IO、不逐帧拼字符串、不向调用线程抛异常</b>：单个回调失败只吞掉，
 * 观测绝不能关掉一条合法连接。
 *
 * <h2>类型语义（不能错）</h2>
 * <ul>
 *   <li>帧/字节/拒绝/压缩都是只增量 → {@link Counter}；</li>
 *   <li>在线会话有开有关 → {@link AtomicLong} + Gauge，<b>不是 Counter</b>；</li>
 *   <li>请求处理耗时 → {@link Timer}，{@code success} 分标签；不发布直方图/百分位，
 *       只保留 count/sum，避免在请求热路径上增加分布统计成本。</li>
 * </ul>
 */
public final class MicrometerEngineMetrics implements EngineMetrics {

    /** 帧头 msgType 只有 1 字节；用数组而非 Map 即可覆盖全部取值。 */
    private static final int MSG_TYPE_SLOTS = 256;

    private final MeterRegistry registry;

    private final AtomicReferenceArray<MsgTypeMetrics> msgTypes =
            new AtomicReferenceArray<>(MSG_TYPE_SLOTS);

    private final ConcurrentHashMap<String, Counter> counters = new ConcurrentHashMap<String, Counter>();

    /** 打开 +1、关闭 -1；不做截断：出现负值说明开关路径不平衡，应让它暴露出来。 */
    private final AtomicLong activeSessions = new AtomicLong();

    private final Counter requestsRejected;

    private final Counter compressedOkFrames;
    private final Counter compressedRejectedFrames;
    private final Counter compressedOkWireBytes;
    private final Counter compressedRejectedWireBytes;
    private final Counter compressedOkPlainBytes;

    public MicrometerEngineMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.requestsRejected = Counter.builder("game.engine.requests.rejected")
                .description("请求被背压拒绝（会话邮箱满或 runtime 已关闭）")
                .register(registry);
        this.compressedOkFrames = compressedFrames("ok");
        this.compressedRejectedFrames = compressedFrames("rejected");
        this.compressedOkWireBytes = compressedBytes("wire", "ok");
        this.compressedRejectedWireBytes = compressedBytes("wire", "rejected");
        this.compressedOkPlainBytes = compressedBytes("plain", "ok");
        registry.gauge("game.engine.sessions.active", activeSessions, AtomicLong::doubleValue);
    }

    @Override
    public void onInboundFrame(byte msgType, int frameBytes) {
        try {
            MsgTypeMetrics m = forType(msgType);
            m.inboundFrames.increment();
            m.inboundBytes.increment(frameBytes);
        } catch (Throwable ignored) {
            // 观测失败不得影响收包。
        }
    }

    @Override
    public void onOutboundFrame(byte msgType, int recipients) {
        try {
            MsgTypeMetrics m = forType(msgType);
            m.outboundResponses.increment();
            if (recipients > 0) {
                m.outboundRecipients.increment(recipients);
            }
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    @Override
    public void onOutboundBytes(int bytes) {
        try {
            if (bytes > 0) {
                counter("game.engine.outbound.bytes", "业务响应出站字节（压缩后，不含 TCP/KCP 开销）")
                        .increment(bytes);
            }
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    @Override
    public void onRequestHandled(byte msgType, long durationNanos, boolean success) {
        try {
            forType(msgType).timer(success).record(durationNanos, TimeUnit.NANOSECONDS);
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    @Override
    public void onRequestRejected() {
        try {
            requestsRejected.increment();
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    @Override
    public void onSessionOpened() {
        try {
            activeSessions.incrementAndGet();
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    @Override
    public void onSessionClosed() {
        try {
            activeSessions.decrementAndGet();
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    @Override
    public void onCompressedFrame(boolean ok, int wireBytes, int plainBytes) {
        try {
            if (ok) {
                compressedOkFrames.increment();
                if (wireBytes > 0) {
                    compressedOkWireBytes.increment(wireBytes);
                }
                if (plainBytes > 0) {
                    compressedOkPlainBytes.increment(plainBytes);
                }
            } else {
                compressedRejectedFrames.increment();
                if (wireBytes > 0) {
                    compressedRejectedWireBytes.increment(wireBytes);
                }
            }
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    @Override
    public void onCleartextCmdPbRequest(byte msgType) {
        try {
            forType(msgType).cleartextRequests.increment();
        } catch (Throwable ignored) {
            // 同上。
        }
    }

    /** 当前活跃会话读数（测试与健康检查用）。 */
    public long activeSessionCount() {
        return activeSessions.get();
    }

    // ------------------------------------------------------------------ 内部

    private MsgTypeMetrics forType(byte msgType) {
        int index = msgType & 0xFF;
        MsgTypeMetrics m = msgTypes.get(index);
        if (m == null) {
            // 无锁懒建：并发首次遇到同一 msgType 时可能多建一个实例，但 CAS 保证只有一个被发布，
            // 多出来的那个没有引用、被回收；指标注册是幂等的（同名同标签返回同一个 Meter）。
            MsgTypeMetrics created = new MsgTypeMetrics(registry, index);
            if (msgTypes.compareAndSet(index, null, created)) {
                m = created;
            } else {
                m = msgTypes.get(index);
            }
        }
        return m;
    }

    private Counter compressedFrames(String result) {
        return Counter.builder("game.engine.compressed.frames")
                .description("压缩帧数量")
                .tag("result", result)
                .register(registry);
    }

    private Counter compressedBytes(String kind, String result) {
        String name = "plain".equals(kind)
                ? "game.engine.compressed.plain.bytes" : "game.engine.compressed.wire.bytes";
        return Counter.builder(name)
                .description("压缩帧字节数（" + kind + "）")
                .tag("result", result)
                .register(registry);
    }

    private Counter counter(String name, String description) {
        Counter counter = counters.get(name);
        if (counter == null) {
            counter = Counter.builder(name).description(description).register(registry);
            Counter existing = counters.putIfAbsent(name, counter);
            if (existing != null) {
                counter = existing;
            }
        }
        return counter;
    }

    /** 单个 msgType 的全部指标；构造时一次性完成名字与标签拼接。 */
    private static final class MsgTypeMetrics {

        private final Counter inboundFrames;
        private final Counter inboundBytes;
        private final Counter outboundResponses;
        private final Counter outboundRecipients;
        private final Counter cleartextRequests;
        private final Timer successTimer;
        private final Timer failureTimer;

        private MsgTypeMetrics(MeterRegistry registry, int msgType) {
            String type = Integer.toString(msgType);
            this.inboundFrames = Counter.builder("game.engine.inbound.frames")
                    .description("收到的完整入站帧")
                    .tag("msg_type", type).register(registry);
            this.inboundBytes = Counter.builder("game.engine.inbound.bytes")
                    .description("入站整帧字节数")
                    .tag("msg_type", type).register(registry);
            this.outboundResponses = Counter.builder("game.engine.outbound.responses")
                    .description("sendResponse 调用次数（不是收件人数）")
                    .tag("msg_type", type).register(registry);
            this.outboundRecipients = Counter.builder("game.engine.outbound.recipients")
                    .description("响应收件人数累计")
                    .tag("msg_type", type).register(registry);
            this.cleartextRequests = Counter.builder("game.engine.cleartext.cmdpb.requests")
                    .description("未压缩的 CmdPb 请求（仅类型 2/4）")
                    .tag("msg_type", type).register(registry);
            this.successTimer = timer(registry, type, "true");
            this.failureTimer = timer(registry, type, "false");
        }

        private Timer timer(MeterRegistry registry, String msgType, String success) {
            return Timer.builder("game.engine.request.duration")
                    .description("请求从分帧到处理器返回的分发耗时（异步处理器不含业务执行时间）")
                    .tag("msg_type", msgType)
                    .tag("success", success)
                    .register(registry);
        }

        private Timer timer(boolean success) {
            return success ? successTimer : failureTimer;
        }
    }
}
