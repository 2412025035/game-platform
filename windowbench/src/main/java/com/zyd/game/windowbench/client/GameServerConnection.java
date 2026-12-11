package com.zyd.game.windowbench.client;

import com.zyd.game.windowbench.client.MessageCodec.Frame;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 与游戏服的一条业务连接：载体 + 消息层 + 请求/响应关联。
 * <p>
 * 它<b>不认识 Protobuf，也不认识 WebSocket</b>：
 * <ul>
 *   <li>载荷是 {@code byte[]} —— PB 编解码在 {@link PbCodec} 里，本类不关心；</li>
 *   <li>传输是 {@link Transport} —— 换成裸 TCP 时本类零改动。</li>
 * </ul>
 * 这两条解耦让"请求/响应关联 + 超时 + 断连"这些容易出错的状态机逻辑
 * 可以用 {@link LoopbackTransport} 离线跑出确定性结果，不必依赖真实服务器。
 *
 * <h2>请求/响应怎么关联</h2>
 * 协议本身<b>没有请求 ID</b>（帧里只有 msgType / cmd / 载荷），所以关联只能靠 cmd：
 * 同一 cmd 上允许多个在途请求，按<b>响应到达顺序</b>依次完成（FIFO）。
 * <p>
 * 这个约定对压测端是够的，因为每个虚拟玩家都是"发一条、等一条"的同步节奏；
 * 但必须知道它的边界：<b>同一连接上对同一 cmd 并发发多条，响应的配对是按顺序的</b>，
 * 若服务端乱序返回就会配错。虚拟玩家默认串行发消息，正是为了避开这个坑。
 *
 * <h2>未匹配的响应</h2>
 * 收到没有在途请求的 cmd（例如服务端主动推送、或超时后才姗姗来迟的响应）时，
 * 交给 {@link #onUnsolicitedMessage} 的处理者；没有处理者就丢弃并计数 ——
 * <b>绝不静默忽略而不留痕迹</b>，否则"响应丢了"这类问题无法定位。
 */
public final class GameServerConnection implements AutoCloseable {

    private final MessageCodec.Decoder decoder = new MessageCodec.Decoder();
    /**
     * cmd → 该 cmd 上的在途请求（FIFO）。
     */
    private final Map<String, java.util.Deque<CompletableFuture<Frame>>> pending = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    /**
     * 载体。两阶段构造：先有连接对象（拿到它的字节入口），再由 {@link #bind} 挂上载体。
     * 用 volatile 是因为构造与 I/O 回调在两个线程上。
     */
    private volatile Transport transport;
    private volatile Consumer<Frame> unsolicitedHandler;
    private volatile long unansweredResponses;
    private volatile long malformedFrames;
    private volatile long timeouts;
    /**
     * 上行帧的压缩阈值（帧压缩 S2）：内层体达到多少字节才考虑压成压缩外层；<b>0 = 关闭（默认）</b>。
     * <p>
     * <b>默认必须是 0</b>：压测的 base 线要与历史留底逐字节可比（见 {@code MessageCodec#maybeCompress}）。
     * 只有压测工具显式给了 {@code --compress-min-bytes>0} 才会传进来，而且压不压还要再过一道
     * "压完是否更小"的判据 —— 这条开关关着时本类的行为与改造前完全一致。
     * <p>
     * 它是 volatile：值由装配线程写（{@code RunOwnEngineBaseline} 起连接前），读发生在压测线程。
     */
    private volatile int compressionMinBodyBytes;

    /**
     * 设置上行帧的压缩阈值（{@code <= 0} = 关闭，默认）。
     * <p>
     * <b>它只影响上行</b>：下行响应是否被压缩由服务端决定（"响应跟随请求"，见
     * {@code game-platform/engine/docs/07-frame-compression.md}），客户端这边只管解开 ——
     * {@link MessageCodec.Decoder} 两种都会解。
     *
     * @param minBodyBytes 内层体达到多少字节才压；{@code <= 0} = 关闭
     * @throws IllegalArgumentException 传了负数（0 与负数语义不同，负数是写错了）
     */
    public void compressionMinBodyBytes(int minBodyBytes) {
        if (minBodyBytes < 0) {
            throw new IllegalArgumentException("压缩阈值不能为负数（0 = 关闭），收到 " + minBodyBytes);
        }
        this.compressionMinBodyBytes = minBodyBytes;
    }

    /**
     * 两阶段构造的第一个阶段：先有对象，再有载体。
     * <p>
     * 为什么不用 {@code GameServerConnection(Transport)} 一步到位：
     * 载体的字节回调必须在<b>建载体的时候</b>就交给它，而回调的目标又需要连接对象 ——
     * 这是个循环依赖。常见的绕法是"用一个可空的中转变量 + 回调里判空"，
     * 但那样在"握手刚完成、服务端立刻推送"这个窗口里，字节会因为中转变量还是 null 而
     * <b>被静默丢掉</b>。压测端对这种丢失零容忍（会表现为"服务器发了但客户端没收到"），
     * 所以改成两阶段：字节入口从一开始就是有效的，永远没有丢字节的窗口。
     */
    public GameServerConnection() {
    }

    /**
     * 一步构造（先建载体再建连接，用于不需要处理"建连瞬间就有字节"的场景）。
     */
    public GameServerConnection(Transport transport) {
        bind(transport);
    }

    /**
     * 把载体挂到本连接上。只能挂一次 —— 换载体应当换连接，否则在途请求会全部对不上。
     */
    public void bind(Transport transport) {
        if (this.transport != null) {
            throw new IllegalStateException("本连接已经绑定过载体，换载体请新建连接");
        }
        this.transport = transport;
    }

    /**
     * 本连接的字节入口：交给 {@link TransportFactory} 作为收到的字节的回调。
     * <p>
     * 注意它<b>任何时候都可以被调用</b>（包括 {@link #bind} 之前），
     * 收到的字节会被解码器缓存下来，不会丢。
     */
    public Transport.ByteSink sink() {
        return this::onBytes;
    }

    /**
     * 便捷方法：按"先建连接对象 → 开载体 → 挂上载体 → 连接"的顺序装配一条连接。
     * <p>
     * 每个需要连游戏服的地方都该用这个方法，而不是自己拼这套顺序 ——
     * 顺序错了就会出现上面说的"握手后立刻推送的第一个字节丢掉"。
     */
    public static GameServerConnection open(TransportFactory factory) throws Exception {
        GameServerConnection connection = new GameServerConnection();
        Transport transport = factory.open(connection.sink());
        connection.bind(transport);
        connection.connect();
        return connection;
    }

    /**
     * 建立连接。连接成功后收到的字节会自动传给解码器。
     */
    public void connect() throws Exception {
        requireTransport().connect();
    }

    private Transport requireTransport() {
        Transport current = transport;
        if (current == null) {
            throw new IllegalStateException("连接尚未绑定载体");
        }
        return current;
    }

    /**
     * 处理没有匹配在途请求的消息（服务端主动推送等）。
     */
    public void onUnsolicitedMessage(Consumer<Frame> handler) {
        this.unsolicitedHandler = handler;
    }

    /**
     * 发一条请求并等待响应。
     *
     * @param cmd     命令号，例如 {@code 0_0}
     * @param payload 载荷（PB 序列化字节）；null 视为空
     * @param timeout 等待上限
     * @return 响应帧
     * @throws IllegalStateException 连接不可用，或对端断开
     * @throws TimeoutException      超时（说明服务器没回，或 cmd 写错了）
     */
    public Frame request(String cmd, byte[] payload, java.time.Duration timeout)
            throws InterruptedException, TimeoutException {
        if (!isActive()) {
            throw new IllegalStateException("连接不可用，cmd=" + cmd);
        }
        CompletableFuture<Frame> future = new CompletableFuture<>();
        pending.computeIfAbsent(cmd, key -> new java.util.concurrent.ConcurrentLinkedDeque<>()).addLast(future);
        try {
            requireTransport().send(MessageCodec.encodeMaybeCompressed(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ,
                    0, cmd, payload, compressionMinBodyBytes));
        } catch (RuntimeException e) {
            removePending(cmd, future);
            throw e;
        }
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            timeouts++;
            removePending(cmd, future);
            throw new TimeoutException("等待响应超时（" + timeout.toMillis() + "ms）: cmd=" + cmd
                    + "；可能原因：cmd 写错、服务端没注册该消息、或服务器压力过大");
        } catch (ExecutionException e) {
            removePending(cmd, future);
            throw new IllegalStateException("请求失败: cmd=" + cmd, e.getCause());
        }
    }

    /**
     * 把收到的字节喂进解码器（由 {@link Transport} 的字节回调驱动）。
     * <p>
     * 一条到达的字节里可能有半条或好几条消息，这里循环取完为止 —— 粘包与半包都在这一层解决。
     * 解码失败视为流已错位：清空缓存并抛错，由上层决定是否重连（继续用只会越错越远）。
     */
    void onBytes(byte[] bytes, int offset, int length) {        decoder.append(bytes, offset, length);
        while (true) {
            Frame frame;
            try {
                frame = decoder.next();
            } catch (IllegalStateException e) {
                malformedFrames++;
                decoder.reset();
                throw e;
            }
            if (frame == null) {
                return;
            }
            dispatch(frame);
        }
    }

    private void dispatch(Frame frame) {
        java.util.Deque<CompletableFuture<Frame>> queue = pending.get(frame.cmd());
        if (queue != null) {
            CompletableFuture<Frame> waiter = queue.pollFirst();
            if (waiter != null && !waiter.isDone()) {
                waiter.complete(frame);
                return;
            }
        }
        // 没有在途请求：可能是服务端主动推送，也可能是超时后才到的响应。
        unansweredResponses++;
        Consumer<Frame> handler = unsolicitedHandler;
        if (handler != null) {
            handler.accept(frame);
        }
    }

    private void removePending(String cmd, CompletableFuture<Frame> future) {
        java.util.Deque<CompletableFuture<Frame>> queue = pending.get(cmd);
        if (queue != null) {
            queue.remove(future);
        }
    }

    /**
     * 连接是否可用。
     */
    public boolean isActive() {
        Transport current = transport;
        return !closed.get() && current != null && current.isActive();
    }

    /**
     * 无匹配在途请求的消息条数。
     * <p>
     * 压测必须暴露这个数：它持续增长通常意味着<b>响应配对错了</b>
     * （例如同一 cmd 并发发多条而服务端乱序返回），而不只是"有推送"。
     */
    public long unansweredResponses() {
        return unansweredResponses;
    }

    /**
     * 协议错位次数（解码失败）。非 0 说明帧格式理解有误，必须立刻查。
     */
    public long malformedFrames() {
        return malformedFrames;
    }

    /**
     * 请求超时次数。
     */
    public long timeouts() {
        return timeouts;
    }

    /**
     * 解码器里还没凑成完整消息的字节数（排障用）。
     */
    public int bufferedBytes() {
        return decoder.bufferedBytes();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Transport current = transport;
        if (current != null) {
            current.close();
        }
        // 把所有在途请求失败掉：否则调用方会一直等到自己的超时，
        // 压测里表现为"关服后大量虚拟玩家阻塞"。
        IllegalStateException cause = new IllegalStateException("连接已关闭");
        pending.values().forEach(queue -> queue.forEach(future -> future.completeExceptionally(cause)));
        pending.clear();
    }
}