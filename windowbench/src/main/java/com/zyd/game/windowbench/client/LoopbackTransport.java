package com.zyd.game.windowbench.client;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 内存回环载体：两端直连、不走网络。
 * <p>
 * 存在的理由：压测端最有价值的部分（消息层、连接层、请求响应关联、虚拟玩家逻辑）
 * 都<b>不该依赖真实网络才能测</b>。有了它，这些逻辑可以在没有服务器的情况下
 * 端到端跑通、跑快、跑出确定性结果；真实服务器只用来验证"最后一公里"。
 * <p>
 * 这也是"载体可替换"这个设计的直接收益：如果压测端直接建在 WebSocket 上，
 * 就没法这样把上层单独测干净。
 *
 * <h2>它刻意保留真实载体的"坏行为"</h2>
 * 虽然不经过网络，但它仍然<b>按字节投递、不保证边界</b>：
 * 上层必须自己处理粘包/半包。如果这里"贴心地"按帧投递，
 * 上层的拆包逻辑就永远得不到验证 —— 测出来的是假的安全感。
 */
public final class LoopbackTransport implements Transport {

    /**
     * 对端（另一端），由 {@link #pair} 建立后互相指向。
     */
    private volatile LoopbackTransport peer;
    private final ByteSink sink;
    private final AtomicBoolean active = new AtomicBoolean(false);
    /**
     * 已发送的字节记录（排障用：能看出"我到底发了什么"）。
     */
    private final List<byte[]> sent = new CopyOnWriteArrayList<>();
    /**
     * 每次投递的字节数上限：用来模拟"半包"。
     * <p>
     * 默认不限；测试里调小（例如 3）就能强制上层把拆包逻辑走一遍。
     */
    private volatile int maxDeliveryChunk = Integer.MAX_VALUE;

    private LoopbackTransport(ByteSink sink) {
        this.sink = sink;
    }

    /**
     * 建立一对互连的回环载体：{@code a.send} 的字节会到达 {@code b} 的回调，反之亦然。
     */
    public static LoopbackTransport[] pair(ByteSink aSink, ByteSink bSink) {
        LoopbackTransport a = new LoopbackTransport(aSink);
        LoopbackTransport b = new LoopbackTransport(bSink);
        a.peer = b;
        b.peer = a;
        return new LoopbackTransport[]{a, b};
    }

    /**
     * 设置单次投递的最大字节数（用于强制触发半包）。
     */
    public void setMaxDeliveryChunk(int bytes) {
        this.maxDeliveryChunk = Math.max(1, bytes);
    }

    /**
     * 建立连接。
     * <p>
     * 一对回环载体是<b>一条链路的两个端点</b>，所以任一端 connect 成功就等于链路两端都可用 ——
     * 这正是"accept 之后服务端侧也有了连接"的语义。若只激活本端，对端的 send 会因为
     * 目标端未激活而被丢弃，表现为"所有请求都超时"。
     */
    @Override
    public void connect() {
        active.set(true);
        LoopbackTransport other = peer;
        if (other != null) {
            other.active.set(true);
        }
    }

    @Override
    public void send(byte[] data) {
        if (!active.get()) {
            throw new IllegalStateException("尚未连接");
        }
        sent.add(data.clone());
        LoopbackTransport target = peer;
        if (target == null || !target.active.get()) {
            return;
        }
        // 分片投递：强制上层处理"一条消息跨多次到达"。
        int chunk = maxDeliveryChunk;
        int at = 0;
        while (at < data.length) {
            int len = Math.min(chunk, data.length - at);
            byte[] part = new byte[len];
            System.arraycopy(data, at, part, 0, len);
            target.sink.accept(part, 0, len);
            at += len;
        }
    }

    @Override
    public boolean isActive() {
        return active.get();
    }

    @Override
    public void close() {
        active.set(false);
    }

    /**
     * 模拟对端断开（例如服务器重启）：本端会立刻变成不可用，供重连逻辑判断。
     */
    public void simulatePeerDisconnect() {
        LoopbackTransport target = peer;
        if (target != null) {
            target.active.set(false);
        }
    }

    /**
     * 本端已发送的全部字节（按次数）。
     */
    public List<byte[]> sentBytes() {
        return new ArrayList<>(sent);
    }
}
