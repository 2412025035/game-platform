package com.zyd.game.windowbench.tools;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.SessionIdentifier;

/**
 * 基准用的<b>广播端</b>：按订阅请求里的帧率向订阅者推帧，并（帧同步语义下）从环形缓冲补发缺帧。
 *
 * <h2>它在被测链路里的位置</h2>
 * 这是"服务端权威状态/帧广播"那个角色：{@code 一个定时器 → 组一帧 → 发给 N 个会话}。
 * 它<b>不</b>经过请求处理链路（没有请求），所以测出来的东西与 {@code pingpong}/{@code lane}
 * 完全不是一回事：那两种是"每帧一个往返"，这里是"每帧一次单向写出 + N 次读"。
 *
 * <h2>为什么定时器由本类自己起（不用引擎的调度器）</h2>
 * 引擎的 {@code SessionScheduler} 是会话侧的内部件（包内可见），而"按帧率推帧"是<b>业务</b>
 * 的行为（真实游戏里是玩法循环）。用一个单线程 {@code ScheduledExecutorService} 就是它的最小形态，
 * 而且这样"帧率"这件事完全由业务侧决定 —— 与真实实现同形。
 *
 * <h2>为什么补帧靠"记住 (seq, 发出时刻)"而不是记住整帧字节</h2>
 * 帧体的填充串是<b>常量</b>（订阅时定下），所以重放一帧只需要那两个数 ——
 * 记住整帧字节会让环形缓冲的大小与载荷大小挂钩（{@code --payload=60000} 时 1 秒缓冲就是 60MB）。
 * <b>代价</b>：补发的帧与原始帧在字节上<b>不逐字相同</b>（只有 filler 相同、时间戳是原始的）——
 * 这正是"补帧"该有的语义：客户端要的是那一帧的<b>内容</b>与<b>原始发出时刻</b>（延迟仍按原始时刻算）。
 *
 * <h2>并发约定</h2>
 * <ul>
 *   <li>{@code subscribers} 是 {@link ConcurrentHashMap}：订阅/退订发生在会话 actor 线程，
 *       遍历发生在定时器线程。</li>
 *   <li>{@code seq} 是 {@code AtomicLong}：定时器线程唯一写，补帧路径只读（用它算可补范围）。</li>
 *   <li>环形缓冲的写（定时器线程）与读（补帧路径，会话 actor 线程）之间用 {@code volatile}
 *       的写指针 + "只读已写区间"来保证：先写 {@code seqRing[i]}/{@code tsRing[i]}，再更新
 *       {@code writtenSeq}。读到 {@code writtenSeq >= s} 才说明那一格已写好。</li>
 *   <li><b>不订阅 {@code SessionCloseEvent}</b>：退订只是"少发一个人"，
 *       而 {@code sendResponse} 对已关闭的会话本来就什么都不发（找不到属主就跳过）。
 *       这里刻意不加第二条清理路径 —— 少一条路径就少一处可能漏。</li>
 * </ul>
 *
 * <h2>构造器签名由框架定死</h2>
 * {@code ExtensionManager} 取的是 {@code (int id)} 构造器并 {@code setAccessible(true)}，
 * 所以本类必须有它，且必须实现 {@code init()/destroy()}（{@link Extension} 是抽象类）。
 */
public class OwnEngineBroadcastExtension extends Extension {

    /**
     * 环形缓冲的最小容量（帧）。取值判据：1 秒 @ 20Hz 只要 20 格，但补帧请求可能晚到几百毫秒，
     * 而 {@code --frame-rate} 可以配到几百 Hz —— 太小会让"补帧"变成"补不到"，
     * 而现象是"帧同步的补帧率很高但补帧数为 0"，很难判断是配置还是实现问题。
     */
    private static final int MIN_RING_CAPACITY = 1024;

    /** 环形缓冲最多记住多少秒的帧（容量 = 帧率 × 它，再取 {@link #MIN_RING_CAPACITY} 与它的较大者）。 */
    private static final int RING_SECONDS = 2;

    /** 订阅者：会话键 → 会话标识（用标识而不是 {@code Session}：发响应只需要标识）。 */
    private final Map<Integer, SessionIdentifier> subscribers = new ConcurrentHashMap<>();

    /** 已发出的最后一帧序号（0 = 还没发过）。 */
    private final java.util.concurrent.atomic.AtomicLong lastSeq = new java.util.concurrent.atomic.AtomicLong();

    /** 定时器；只在第一个订阅到来时创建，{@link #destroy()} 里关。 */
    private volatile ScheduledExecutorService ticker;

    /** 环形缓冲的容量与两段数据；订阅时按帧率一次性分配（之后不再变）。 */
    private volatile long[] seqRing = new long[0];
    private volatile long[] tsRing = new long[0];
    /** 已经写好的最大序号（读者据此判断某一格是否可读）。 */
    private volatile long writtenSeq;

    /** 订阅参数（第一个订阅者决定；之后不一致只告警 —— 见 {@link #onSubscribe}）。 */
    private volatile int frameRateHz;
    private volatile int payloadBytes;
    private volatile String filler = "";

    /** 启动期由 {@code setServerContext} 注入；之后只读。 */
    private ServerContext serverContext;

    /**
     * @param id 扩展 id，由 {@code extension.yaml} 提供（本基准用 2 —— 与认领扩展的 1 并列）
     */
    public OwnEngineBroadcastExtension(int id) {
        super(id);
    }

    @Override
    public void setServerContext(ServerContext server) {
        // 先存再交给父类：父类会登记监听方法，之后它们就可能被调用了。
        this.serverContext = server;
        super.setServerContext(server);
    }

    @Override
    public void init() {
    }

    @Override
    public void destroy() {
        ScheduledExecutorService current = ticker;
        ticker = null;
        if (current != null) {
            current.shutdownNow();
        }
        subscribers.clear();
    }

    /**
     * 订阅：登记会话，并在<b>第一个</b>订阅者到来时按请求的帧率起定时器。
     *
     * <h2>为什么帧率与载荷由客户端在订阅里给</h2>
     * 服务端没有"从配置读压测参数"的渠道（{@code extension.yaml} 只有 id 与类名），
     * 而<b>外部模式</b>下压测端与引擎是两台 JVM —— 用系统属性就意味着"两边必须手工对齐一个数"，
     * 而漏对齐的表现是"客户端按 50Hz 数、服务端按 20Hz 发"，数字全错却看不出来。
     * 让客户端在订阅里声明，服务端<b>回显</b>实际生效的帧率，这个不一致就不可能悄悄发生。
     *
     * <h2>为什么后续订阅者参数不一致只告警</h2>
     * 本基准的所有连接用同一套参数（同一个命令行），不一致只可能来自"两轮不同参数的压测
     * 共用一个引擎"。这时改帧率会让<b>已经在跑</b>的连接读数失真 —— 保留首个参数 + 告警
     * 是两者取轻。
     *
     * <h2>为什么最后一个参数是 {@link Session} 而不是 {@code SessionIdentifier}</h2>
     * <b>这是本框架的一条硬约束</b>（2026-10-19 实测踩到）：{@code CmdPbRequestListener} 用
     * {@code recipient.getPropValue(lastParameterType)} 取第三个实参，而会话的属性表里
     * <b>只登记了 {@code Session.class}</b> —— 写成 {@code SessionIdentifier} 时传进来的是
     * <b>{@code null}</b>（现象是 {@code NullPointerException: ... "session" is null}，
     * 而调用点看起来完全正常）。
     * <p>
     * <b>代价</b>：最后一个参数是 {@code Session} 时，框架<b>不再</b>做"会话必须已验证"的检查
     * （见 {@code CmdPbRequestListener} 的构造期判据）。所以这里<b>自己查一次</b>
     * {@code isValidated()} —— 否则未认领的 UDP 会话也能订阅上，而它收到的帧会让人以为
     * "认领不重要"。
     *
     * @param cmd     命令号（等于 {@link OwnEngineBroadcastProtocol#SUBSCRIBE_CMD}）
     * @param request 订阅请求（帧率 + 目标载荷字节数）
     * @param session 订阅者（<b>已认领</b>的 UDP 会话）
     */
    @ListenCmdPbRequest(OwnEngineBroadcastProtocol.SUBSCRIBE_CMD)
    public void onSubscribe(String cmd, Message request, Session session) {
        if (session == null || !session.isValidated()) {
            // 见方法注释最后一段：用 Session 参数时框架不查"已验证"，必须自己查。
            com.zyd.game.engine.api.log.EngineLogger.defaultLog.warn(
                    "<OwnEngineBroadcastExtension> 拒绝未认领会话的订阅（session={}）："
                            + "UDP 会话必须先经可靠通道登录拿票、在 UDP 上认领，再来订阅。", session);
            return;
        }
        int requestedRate = request.getInt(OwnEngineBroadcastProtocol.FIELD_FRAME_RATE_HZ);
        int requestedPayload = request.getInt(OwnEngineBroadcastProtocol.FIELD_PAYLOAD_BYTES);
        int rate = requestedRate > 0 ? requestedRate : 20;
        int payload = Math.max(0, requestedPayload);

        synchronized (this) {
            if (frameRateHz == 0) {
                frameRateHz = rate;
                payloadBytes = payload;
                filler = OwnEngineBroadcastProtocol.filler(payload);
                int capacity = Math.max(MIN_RING_CAPACITY, rate * RING_SECONDS);
                seqRing = new long[capacity];
                tsRing = new long[capacity];
                startTicker(rate);
            } else if (frameRateHz != rate || payloadBytes != payload) {
                com.zyd.game.engine.api.log.EngineLogger.defaultLog.warn(
                        "<OwnEngineBroadcastExtension> 订阅参数与首个订阅者不一致（首个 {}Hz/{}B，本次 {}Hz/{}B）："
                                + "保留首个参数。若这是两轮不同参数的压测共用一个引擎，请分两次起引擎。",
                        frameRateHz, payloadBytes, rate, payload);
            }
        }
        subscribers.put(session.getSessionIdKey(), session);

        ProtobufMessage ack = ProtobufMessage.create(OwnEngineBroadcastProtocol.SUBSCRIBE_ACK_CLASS);
        ack.putLong(OwnEngineBroadcastProtocol.FIELD_FIRST_SEQ, lastSeq.get() + 1);
        ack.putInt(OwnEngineBroadcastProtocol.FIELD_FRAME_RATE_HZ, frameRateHz);
        sendCmdPbResponse(OwnEngineBroadcastProtocol.SUBSCRIBE_CMD, ack, session);
    }

    /**
     * 补帧：把 {@code [fromSeq, toSeq]} 里仍在环形缓冲中的帧<b>补发给请求者一个人</b>。
     *
     * <h2>为什么补发的帧用 {@link OwnEngineBroadcastProtocol#FRAME_CMD}</h2>
     * 客户端只需要一条"按 seq 归并"的路径：补发的帧与正常帧在客户端走同一段代码，
     * 于是"补帧有没有生效"这件事在客户端是<b>可观测的</b>（seq 落在期望值之前 = 补帧到达）。
     * 若另开一个"补帧响应"类型，客户端就要维护两套归并逻辑 —— 而两套逻辑的差异只在线上暴露。
     *
     * <h2>为什么还回一条 ack</h2>
     * ack 里的 {@code replayed} 让客户端能区分"服务端没有这些帧了（缓冲太小）"与
     * "帧还在路上"—— 否则补帧率很高而 recovered 为 0 时，无法判断是缓冲不够还是实现坏了。
     *
     * @param cmd     命令号（等于 {@link OwnEngineBroadcastProtocol#NACK_CMD}）
     * @param request 补帧请求（{@code fromSeq} / {@code toSeq}，含两端）
     * @param session 请求者（只给它补发，不打扰其它订阅者）
     */
    @ListenCmdPbRequest(OwnEngineBroadcastProtocol.NACK_CMD)
    public void onNack(String cmd, Message request, Session session) {
        if (session == null || !session.isValidated()) {
            // 与 onSubscribe 同一条判据：用 Session 参数时框架不查"已验证"。
            return;
        }
        long from = request.getLong(OwnEngineBroadcastProtocol.FIELD_FROM_SEQ);
        long to = request.getLong(OwnEngineBroadcastProtocol.FIELD_TO_SEQ);
        long[] seqs = seqRing;
        long[] times = tsRing;
        long newest = writtenSeq;
        int capacity = seqs.length;
        int replayed = 0;
        if (capacity > 0 && from > 0 && to >= from) {
            // 只补"仍在缓冲里"的那一段：太老的已经绕回被覆盖了。
            long oldest = Math.max(1, newest - capacity + 1);
            long start = Math.max(from, oldest);
            long end = Math.min(to, newest);
            for (long seq = start; seq <= end; seq++) {
                int slot = (int) ((seq - 1) % capacity);
                if (seqs[slot] != seq) {
                    // 该格已被更新的一帧覆盖（写指针绕回来了）：从这里开始都不再可补。
                    break;
                }
                sendFrame(session, seq, times[slot]);
                replayed++;
            }
        }
        ProtobufMessage ack = ProtobufMessage.create(OwnEngineBroadcastProtocol.NACK_ACK_CLASS);
        ack.putInt(OwnEngineBroadcastProtocol.FIELD_REPLAYED, replayed);
        sendCmdPbResponse(OwnEngineBroadcastProtocol.NACK_CMD, ack, session);
    }

    /**
     * 起定时器（<b>只在第一个订阅者到来时调一次</b>，由 {@code synchronized (this)} 保证）。
     * <p>
     * 用 {@code scheduleAtFixedRate} 而不是 {@code scheduleWithFixedDelay}：前者表达的是
     * "按固定帧率发"（真实游戏循环的语义），后者会让"发一帧慢了"永久拉低后续帧率 ——
     * 那时测出来的帧率取决于"第一帧有多慢"，与配置无关。
     * <p>
     * <b>线程名</b>带上模块名：这个线程会出现在线程转储里，叫 {@code pool-1-thread-1} 时
     * 谁都不知道它是压测测试样例起的。
     */
    private void startTicker(int rate) {
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "bench-broadcast-ticker");
            thread.setDaemon(true);
            return thread;
        });
        long periodNanos = Math.max(1L, 1_000_000_000L / rate);
        executor.scheduleAtFixedRate(this::tick, periodNanos, periodNanos, TimeUnit.NANOSECONDS);
        this.ticker = executor;
    }

    /** 发一帧给全部订阅者（定时器线程调用）。 */
    private void tick() {
        try {
            long seq = lastSeq.incrementAndGet();
            long sentAt = System.nanoTime();
            long[] seqs = seqRing;
            long[] times = tsRing;
            if (seqs.length > 0) {
                int slot = (int) ((seq - 1) % seqs.length);
                // 先写数据、再发布序号：读者看到 writtenSeq >= seq 才读那一格，
                // 于是"读到未写完的格"不可能发生（不需要锁）。
                seqs[slot] = seq;
                times[slot] = sentAt;
                writtenSeq = seq;
            }
            Collection<SessionIdentifier> recipients = subscribers.values();
            if (recipients.isEmpty()) {
                return;
            }
            sendFrame(recipients, seq, sentAt);
        } catch (Throwable t) {
            // 定时任务里抛异常会让 scheduleAtFixedRate 永久停掉这个任务（JDK 的语义），
            // 于是"广播停了"而压测端只看到"帧率变 0"。必须自己保底并留下痕迹。
            com.zyd.game.engine.api.log.EngineLogger.defaultLog.error(
                    "<OwnEngineBroadcastExtension> 推帧失败（定时任务继续，但这一帧丢了）", t);
        }
    }

    private void sendFrame(SessionIdentifier recipient, long seq, long sentAt) {
        sendFrame(java.util.Collections.singletonList(recipient), seq, sentAt);
    }

    private void sendFrame(Collection<? extends SessionIdentifier> recipients, long seq, long sentAt) {
        ProtobufMessage frame = ProtobufMessage.create(OwnEngineBroadcastProtocol.FRAME_CLASS);
        frame.putLong(OwnEngineBroadcastProtocol.FIELD_SEQ, seq);
        frame.putLong(OwnEngineBroadcastProtocol.FIELD_SENT_AT_NANOS, sentAt);
        frame.putInt(OwnEngineBroadcastProtocol.FIELD_PAYLOAD_BYTES, payloadBytes);
        frame.putString(OwnEngineBroadcastProtocol.FIELD_FILLER, filler);
        sendCmdPbResponse(OwnEngineBroadcastProtocol.FRAME_CMD, frame, recipients);
    }

    /** 当前订阅者数（诊断用；不进压测指标 —— 那是客户端侧的事）。 */
    int subscriberCount() {
        return subscribers.size();
    }
}
