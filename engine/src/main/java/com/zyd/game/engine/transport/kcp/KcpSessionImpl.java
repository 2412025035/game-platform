package com.zyd.game.engine.transport.kcp;

import java.net.InetSocketAddress;
import java.util.function.Consumer;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.session.SessionImpl;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.DatagramPacket;
import io.netty.util.concurrent.Future;

/**
 * KCP 会话：一个<b>对端地址 + conv</b> 对应一个会话。
 *
 * <h2>与裸 UDP 会话的关系</h2>
 * 相同点：一条 {@link DatagramChannel} 服务全部对端，所以 {@link #closeTransport()} 什么都
 * 不做（返回已完成的 future）—— 真去关 Channel 会把整个端点上的玩家一起断掉。
 * <p>
 * 不同点：裸 UDP 的会话键是<b>源地址</b>，KCP 的键是<b>源地址 + conv</b>。理由：
 * 同一个客户端重连（换 conv）时应该是新连接，而旧连接可能还在超时窗口里；只用地址当键会让
 * “新连接的数据报喂进旧连接的 KCP 状态机”，现象是“重连后第一条消息丢失”。
 *
 * <h2>写出为什么是“拷贝 + 投递到 EventLoop”</h2>
 * KCP 状态机非线程安全（见 {@link KcpConnection}）。业务线程调用
 * {@link #writeOutByteBuf(ByteBuf, Consumer)} 时不能直接碰它，所以这里只做两件事：
 * <b>把字节复制出来</b>（调用方返回后会释放原缓冲），<b>把“发送”投递到 Channel 的
 * EventLoop</b>。EventLoop 上还跑着入站与定时器，于是 KCP 状态只有一条线程在碰。
 * <p>
 * <b>监听者的语义</b>：返回 {@code true} 表示“已接收并投递”，监听者立即收到 {@code true}；
 * 它<b>不</b>代表对端已收到（KCP 会重传）。返回 {@code false} 只发生在会话已不可写时。
 *
 * <h2>关闭</h2>
 * KCP 没有 FIN/挥手。关会话只是把它从会话表里摘掉，对端靠自己的重传超时发现 ——
 * 所以“关闭”对 KCP 来说是<b>本端不再处理</b>，而不是“通知对端”。
 *
 * <h2>并发约定</h2>
 * 入站与定时器在 EventLoop 上；{@code claimedReliableSession} 是 {@code volatile}
 * （入站线程写、业务线程读）；关闭标记与输入缓冲的并发语义由 {@link SessionImpl} 承担。
 */
public class KcpSessionImpl extends SessionImpl {

    /** 本会话的对端地址。 */
    private final InetSocketAddress remoteAddress;

    /**
     * 认领本会话的那条<b>可靠通道</b>会话；{@code null} = 尚未认领。
     * <p>
     * 与 {@code UdpSessionImpl} 同一语义：它只是“归属”，不是“能不能用”。
     * {@code volatile}：认领帧在 EventLoop 上写，使用前校验/日志在业务线程读。
     */
    private volatile SessionIdentifier claimedReliableSession;

    /** 是否已经为“未认领消息被丢弃”打过一次告警（每会话限流）。 */
    private boolean unclaimedDropReported;

    /** 是否已经为“非法消息被丢弃”打过一次告警（与未认领分开：两类失败同时发生）。 */
    private boolean invalidDropReported;

    /**
     * KCP 状态机；由 {@link KcpSessionManager#openSession} 在构造后立刻注入（两阶段构造）。
     * <p>
     * <b>为什么不是 final</b>：出站回调需要引用会话（加密要读会话上的密钥），
     * 而会话构造时又需要连接 —— 用一个 setter 打破环，比“先造连接再造会话、回调里用数组占位”
     * 清楚得多。注入只发生一次，之后只读。
     */
    private KcpConnection connection;

    /**
     * 按需推进器（P1-2，2026-12-07）；{@code null} = 未注入（例如纯客户端的用例）。
     * <p>
     * 由 {@link KcpSessionManager} 在会话建立时注入，只在 EventLoop 上读写。
     */
    private KcpTicker ticker;

    /** 是否已为这条会话挂了一个推进任务（只在 EventLoop 上读写）。 */
    private boolean tickScheduled;

    /** 已挂任务的到期时间（32 位毫秒；只用于"防早醒"与诊断）。 */
    private int nextTickMs;

    /** 会话管理器（取 AEAD 密钥解析等）。 */
    private final KcpSessionManager manager;

    /**
     * 本会话当前使用的 AEAD 密钥；{@code null} = 明文（或端点未加密）。
     * <p>
     * 由入站路径在<b>解密成功之后</b>设置（它知道哪个候选密钥解开了这个数据报），
     * 出站路径直接用它 —— 这样 keyId 冲突时也不会用错钥匙（不靠 keyId 反查）。
     * 只在 EventLoop 上读写。
     */
    private KcpAead aeadKey;

    /** 出站 nonce 状态；密钥变了就重建（nonce 唯一性只在同一把钥匙下有意义）。 */
    private KcpAead.Outbound outbound;

    /** 已经为“端点要求加密但会话还没有密钥”打过一次告警。 */
    private boolean sendWithoutKeyReported;

    KcpSessionImpl(DatagramChannel channel, InetSocketAddress remoteAddress, KcpSessionManager manager) {
        // 0 = 不使用会话级累积器：KCP 会先把分段重组成一条完整消息，再走 dispatchFramesOnly。
        super(channel, ipOf(remoteAddress), 0);
        this.remoteAddress = remoteAddress;
        this.manager = manager;
    }

    /** 注入 KCP 状态机（只由 {@link KcpSessionManager#openSession} 调一次）。 */
    void setConnection(KcpConnection connection) {
        this.connection = connection;
    }

    private static String ipOf(InetSocketAddress address) {
        if (address.getAddress() != null) {
            return address.getAddress().getHostAddress();
        }
        return address.getHostString();
    }

    /** 对端地址；会话归属与下行收件人都靠它。 */
    public InetSocketAddress getRemoteAddress() {
        return remoteAddress;
    }

    /** KCP 连接标识（线上字段；日志与会话键里用）。 */
    int conv() {
        return connection.conv();
    }

    /** KCP 连接（包内可见：只给入站处理器与定时器用）。 */
    KcpConnection connection() {
        return connection;
    }

    /** 注入按需推进器（只由 {@link KcpSessionManager#openSession} 调一次）。 */
    void setTicker(KcpTicker ticker) {
        this.ticker = ticker;
    }

    /**
     * 确保这条会话在需要的时候会被推进（幂等、无待办时不挂任务）。
     * <p>
     * 调用点：入站处理完（可能产生了待回 ACK）、发出数据后（产生了待确认分段）、
     * 以及安全网（每 1 秒扫一遍补挂）。见 {@link KcpTicker}。
     */
    void ensureScheduled() {
        KcpTicker current = this.ticker;
        if (current != null) {
            current.ensureScheduled(this);
        }
    }

    /** 是否还有需要 flush 的内容（待发 / 待确认 / 待回 ACK / 窗口探测）。 */
    boolean hasPendingOutput() {
        KcpConnection current = this.connection;
        return current != null && current.pendingOutput();
    }

    /** 是否已挂推进任务（只在 EventLoop 上有效）。 */
    boolean tickScheduled() {
        return tickScheduled;
    }

    /** 记录已挂任务的到期时间（由 {@link KcpTicker} 在挂任务时调用）。 */
    void markTickScheduled(int dueMs) {
        this.tickScheduled = true;
        this.nextTickMs = dueMs;
    }

    /** 任务已触发（或会话将关闭），清除标记。 */
    void clearTickScheduled() {
        this.tickScheduled = false;
    }

    /** 已挂任务的到期时间（32 位毫秒）；没有任务时为最后一次的值，仅诊断用。 */
    int nextTickMs() {
        return nextTickMs;
    }

    /** 喂入一个数据报（只能在 EventLoop 上调用）。{@code length} 是数据报的真实长度。 */
    int input(byte[] datagram, int length) {
        return connection.input(datagram, 0, length);
    }

    /** 取一条完整消息（只能在 EventLoop 上调用）。 */
    int receive(byte[] dst) {
        return connection.receive(dst, 0, dst.length);
    }

    /** 下一条消息长度；{@code -1} = 还没收齐（只能在 EventLoop 上调用）。 */
    int peekSize() {
        return connection.peekSize();
    }

    /** 推进时钟（只能在 EventLoop 上调用）。 */
    void tick(int nowMs) {
        connection.update(nowMs);
    }

    /** 立刻发送待发数据/ACK（只能在 EventLoop 上调用）。 */
    void flush() {
        connection.flush();
    }

    /** 是否已死链；死链后调用方应关会话，而不是继续重传。 */
    boolean isDead() {
        return connection.isDead();
    }

    /** 待发 + 已发未确认的分段数（排查“消息压着不发”时看它）。 */
    public int waitSnd() {
        return connection.waitSnd();
    }

    /**
     * 记录本会话的 AEAD 密钥（入站解密成功后由 {@link KcpInboundHandler} 调）。
     * <p>
     * <b>为什么传密钥对象而不是 keyId</b>：keyId 是派生的 31 位值，会话多时可能冲突；
     * 入站路径已经知道“哪个候选密钥解开了这个数据报”，直接用它出站就不会用错钥匙。
     */
    void setAeadKey(KcpAead key) {
        if (this.aeadKey != key) {
            this.aeadKey = key;
            this.outbound = key == null ? null : key.newOutbound();
        }
    }

    /** 本会话当前使用的 keyId；{@code 0} = 明文。给日志用。 */
    int aeadKeyId() {
        return aeadKey == null ? 0 : aeadKey.keyId();
    }

    /**
     * 把一个 KCP 数据报加密后写到对端（由 {@link KcpConnection} 的输出回调在 EventLoop 上调用）。
     * <p>
     * <b>明文与加密在这里分道</b>：端点要求加密但会话还没有密钥时<b>不发</b> ——
     * 发出去对端也解不开，而且会让“密钥没配上”表现成“对端丢包”。每会话只告警一次。
     *
     * <h2>为什么是 {@code writeAndFlush}，不是"先 write 再攒一次 flush"（2026-10-20 实测）</h2>
     * 试过把它拆成 {@code write} + 在调用方任务末尾 flush 一次，想摊薄 Netty 的写记账。
     * <b>实测是负收益，已回退</b>：单端点推送从 **61 009 帧/秒掉到 37 573**（p50 69ms → 1.57s、
     * 丢帧 0% → 0.26%）。原因很清楚 —— 本结构里<b>每个 EventLoop 任务只带一条消息</b>
     * （广播的 N 个收件人是 N 个独立任务），所以"攒"根本攒不到东西，
     * 而 {@code write} 与 {@code flush} 分开会让 outbound 管线**走两遍**。
     * <p>
     * 结论：要真正批量，必须在"一次 tick 的 N 个收件人"层面合并（一个任务里 write N 次、
     * flush 一次），那是引擎侧的接口改动，不在单条消息的发送函数里。
     * 详细数据见 {@code archive/module-docs/windowbench/own-engine-baseline-experiments-2026-10.md} 十一·二·六。
     */
    void sendDatagram(byte[] data, int offset, int length) {
        byte[] wire;
        if (aeadKey == null) {
            if (manager.isAeadEnabled()) {
                if (!sendWithoutKeyReported) {
                    sendWithoutKeyReported = true;
                    EngineLogger.defaultLog.warn("<KcpSessionImpl> 端点要求 AEAD，但会话 {} 还没有可用密钥，"
                            + "本次数据报未发送：这通常意味着客户端在拿到每会话密钥之前就发了包。", this);
                }
                return;
            }
            wire = java.util.Arrays.copyOfRange(data, offset, offset + length);
        } else {
            wire = aeadKey.encrypt(data, offset, length, outbound);
        }
        ByteBuf buffer = Unpooled.wrappedBuffer(wire);
        channel.writeAndFlush(new DatagramPacket(buffer, remoteAddress)).addListener(future -> {
            if (!future.isSuccess()) {
                EngineLogger.defaultLog.warn("<KcpSessionImpl> 向 {} 写数据报失败", remoteAddress,
                        future.cause());
            }
        });
    }

    /** 认领本会话的那条可靠会话；{@code null} = 尚未认领。 */
    public SessionIdentifier getClaimedReliableSession() {
        return claimedReliableSession;
    }

    /** 归属可靠会话的 {@code sessionIdKey}；{@code -1} = 尚未认领。 */
    public int getClaimedReliableSessionIdKey() {
        SessionIdentifier reliable = claimedReliableSession;
        return reliable == null ? -1 : reliable.getSessionIdKey();
    }

    /** 认领成功时记录归属；只由 {@code KcpInboundHandler} 在认领成功那一条路径上调用。 */
    void setClaimedReliableSession(SessionIdentifier reliableSession) {
        this.claimedReliableSession = reliableSession;
    }

    /** 第一次返回 {@code true}（调用方据此打一条 WARN，其余靠计数）。 */
    boolean markUnclaimedDropReported() {
        if (unclaimedDropReported) {
            return false;
        }
        unclaimedDropReported = true;
        return true;
    }

    /** 第一次返回 {@code true}；与未认领标记分开（两类失败的处置不同）。 */
    boolean markInvalidDropReported() {
        if (invalidDropReported) {
            return false;
        }
        invalidDropReported = true;
        return true;
    }

    /**
     * KCP 没有“连接”可关：共享的 DatagramChannel 属于整个端点。
     * <p>
     * 返回<b>已完成</b>的 future，于是 {@link SessionImpl#close(String)} 里
     * “标记 closed + 释放输入缓冲”照常执行，只是不碰 Channel。
     */
    @Override
    protected Future<Void> closeTransport() {
        return channel.newSucceededFuture();
    }

    /**
     * 写出：拷贝 + 投递到 EventLoop（见类注释）。
     * <p>
     * <b>所有权</b>：返回 {@code true} 时字节已经被复制，调用方可以立即释放原 {@link ByteBuf}；
     * 返回 {@code false} 时调用方负责释放（与 {@code SessionManager.sendResponseToSession} 一致）。
     */
    @Override
    public boolean writeOutByteBuf(ByteBuf byteBuf, Consumer<Boolean> listener) {
        if (!canWrite()) {
            if (listener != null) {
                listener.accept(Boolean.FALSE);
            }
            return false;
        }
        byte[] payload = new byte[byteBuf.readableBytes()];
        byteBuf.getBytes(byteBuf.readerIndex(), payload);
        // KCP 状态只能在 EventLoop 上碰：业务线程只做“复制 + 投递”。
        // 投递失败（EventLoop 已关闭）时不能静默：返回 false 让调用方释放缓冲。
        try {
            channel.eventLoop().execute(() -> {
                connection.send(payload, 0, payload.length);
                connection.flush();
                // P1-2：发出数据后产生了"待确认 / 可能重传 / 待回 ACK"，必须挂上推进任务，
                // 否则对端丢包时永远不会重传（没有定时器去 tick）。
                ensureScheduled();
            });
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<KcpSessionImpl> 向 {} 投递发送任务失败（EventLoop 已关闭？）",
                    remoteAddress, e);
            if (listener != null) {
                listener.accept(Boolean.FALSE);
            }
            return false;
        }
        // 【所有权】返回 true 的约定是“缓冲的所有权已交给本方法”（TCP/UDP 是交给 Netty 写出后释放）。
        // 这里已经复制了字节，所以必须自己释放 —— 否则每响应一次泄漏一块 direct buffer
        // （实测：4 连接跑 5 秒就被 ResourceLeakDetector 报 LEAK，堆栈指向 Response.getData）。
        // 调用方（SessionManager.sendResponseToSession）只在返回 false 时释放，所以这一行不能省；
        // 也正因为如此，它必须在“确定返回 true”之后才执行（放在 try 之前会与调用方重复释放）。
        byteBuf.release();
        if (listener != null) {
            listener.accept(Boolean.TRUE);
        }
        return true;
    }

    @Override
    public String toString() {
        return "KcpSessionImpl[sessionId=" + getSessionIdKey() + ", peer=" + remoteAddress
                + ", conv=" + Integer.toUnsignedString(connection.conv()) + "]";
    }
}
