package com.zyd.game.engine.transport.kcp;

import java.net.InetSocketAddress;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.constants.ConfigConst;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.SessionCloseReason;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.transport.AbstractInboundHandler;
import com.zyd.game.engine.transport.udp.UdpClaimProtocol;
import com.zyd.game.engine.transport.udp.UdpClaimRegistry;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.DatagramPacket;

/**
 * KCP 入站处理器：<b>(源地址, conv) → 会话</b>，然后让 KCP 做可靠有序，再按“一条消息 = 一条帧”派发。
 *
 * <h2>与裸 UDP 的差别</h2>
 * <ul>
 *   <li>裸 UDP 的数据报边界就是帧边界（D8：不跨数据报累积）；KCP 的数据报是<b>传输分段</b>，
 *       一条消息可能跨多个数据报 —— 但 KCP 会把它<b>重组</b>成一条完整消息再交给我们。
 *       所以这里仍然是“一条消息 = 一条帧”，<b>不需要</b>会话级累积器。</li>
 *   <li>裸 UDP 的会话键是源地址；KCP 是（源地址, conv）。</li>
 *   <li>裸 UDP 的坏包只丢自己；KCP 的坏数据报同样只丢自己（{@link KcpConnection#input} 返回负数），
 *       但<b>已处理的合法分段仍然生效</b>（C 的 input 是边解析边应用）。</li>
 * </ul>
 *
 * <h2>认领（与裸 UDP 共用同一套协议与登记表）</h2>
 * KCP 的会话同样“凭空出现”，所以入口规则完全一致：
 * <ul>
 *   <li>消息类型是 {@code UDP_CLAIM} / {@code UDP_CLAIM_ACK} → 就地处置（校验 token 并回应答），
 *       <b>永远不进通用派发</b>（101/102 落到处理器表会抛异常）；</li>
 *   <li>会话未认领且消息不是认领帧 → <b>丢弃 + 计数</b>（不回应答、不关会话）。</li>
 * </ul>
 * <b>认领帧必须是一条独立的 KCP 消息</b>（22 字节），因为它要独占“一个消息边界”——
 * 与裸 UDP 上“独占一个数据报”是同一条约定。应答（6 字节 {@code UDP_CLAIM_ACK}）
 * 也是一条独立消息。
 *
 * <h2>死链</h2>
 * 某个分段重传次数达到上限后 KCP 进入死链（{@code isDead()}）。此时继续留着会话只会
 * 让“客户端以为还连着、服务端永远收不到”，所以<b>关会话</b>并让客户端重连。
 * 这与裸 UDP 的“坏包不关会话”不矛盾：坏包是<b>单条数据报</b>的问题，死链是
 * <b>整条连接</b>已经无法推进。
 *
 * <h2>并发约定</h2>
 * 一个端点一个实例，只挂在<b>那一条</b> DatagramChannel 的管线上；Netty 把一条 Channel
 * 固定绑在一个 EventLoop 上，所以 {@code channelRead0}、KCP 状态机、定时器都在同一条线程。
 */
public class KcpInboundHandler extends SimpleChannelInboundHandler<DatagramPacket> {

    private static final String LOG_TAG = "KcpInboundHandler";

    /**
     * 入站处理完是否<b>立刻</b> flush（默认 {@code false} = 不立刻，让 ACK 搭下一次出站的班车）。
     * <p>
     * <b>为什么默认不立刻</b>：诊断测量（{@code KcpDatagramPackingReport}，2026-10-23）显示，
     * 立刻 flush 会把 ACK 单独发出去，业务响应随后在自己的任务里再 flush 一次 ——
     * 于是每个请求-响应在服务端占<b>两个</b>数据报（实测 2.00 报/消息）。不立刻 flush 后，
     * ACK 与响应装进同一个数据报（实测 <b>1.00 报/消息、每报 2 段</b>），
     * 线上少一个数据报（约 52 字节）与一次 syscall；吞吐在回环上测不出差异（见
     * {@code game-platform/engine/docs/03-config-and-transport.md} 二十二·九）。
     * <p>
     * <b>代价</b>：纯 ACK 场景（对端发帧但本端不回应）确认最多晚一个 {@code kcp.interval}
     * （默认 10ms）—— 由 {@code KcpNettyEngine} 的定时器兜底 flush，RTO 最小值 100ms，留有余量。
     * <p>
     * <b>怎么退回原行为</b>：{@code -Dcom.zyd.game.engine.kcp.flushAfterInput=true}。
     * 保留这个开关是因为它只影响"ACK 何时出门"，不影响协议语义；出问题时能立刻对比两种行为。
     */
    private static final boolean FLUSH_AFTER_INPUT =
            Boolean.getBoolean("com.zyd.game.engine.kcp.flushAfterInput");

    private final GameServerEngine server;
    private final KcpSessionManager sessionManager;

    /**
     * 是否已经为“解不开的数据报”打过一次告警。
     * <p>
     * 与会话级限流不同：解不开时<b>还找不到会话</b>（conv 在密文里），所以只能按端点限流。
     * 累计量由 {@link KcpSessionManager#droppedUndecryptableDatagrams()} 回答。
     * 普通 {@code boolean} 足够：本处理器只挂一条 Channel 的管线（单线程）。
     */
    private boolean undecryptableReported;

    /** 一条消息的最大字节数（= 4 字节长度前缀 + {@code tcpInByteNumLimit}）。 */
    private final int maxMessageBytes;

    /**
     * 收消息的复用缓冲（单线程：本处理器只挂一条 Channel 的管线）。
     * <p>
     * 派发时 {@code dispatchFramesOnly} 会把帧<b>复制</b>出去，所以下一条消息可以覆盖它。
     */
    private final byte[] messageBuffer;

    /**
     * 入站数据报的复用读缓冲（明文端点用）。
     * <p>
     * <b>为什么可以复用</b>（P1-2，2026-12-07）：{@code Kcp.input} 会把每个分段的字节
     * <b>复制</b>进 {@code KcpSegment.data}；本方法返回后不会再有人持有这块数组。
     * 因此省掉每个数据报一次 {@code new byte[readable]}（1400 字节量级）不会改变语义，
     * 只把分配次数从「每个数据报一次」降到「每次扩容一次」。
     * <p>
     * 只在<b>明文</b>路径用：AEAD 路径的 {@code decrypt} 自己返回新数组（长度=明文长度）。
     */
    private byte[] datagramBuffer = new byte[0];

    private byte[] datagramBuffer(int needed) {
        if (datagramBuffer.length < needed) {
            datagramBuffer = new byte[needed];
        }
        return datagramBuffer;
    }

    KcpInboundHandler(GameServerEngine server, KcpSessionManager sessionManager) {
        this.server = server;
        this.sessionManager = sessionManager;
        this.maxMessageBytes = ConfigConst.MESSAGE_BYTE_NUM_SIZE + server.getConfig().getTCPInByteNumLimit();
        this.messageBuffer = new byte[maxMessageBytes];
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
        InetSocketAddress peer = packet.sender();
        ByteBuf content = packet.content();
        int readable = content.readableBytes();

        // 【AEAD 在“找会话”之前】密文头里有 keyId，但 conv 在密文里 —— 所以必须先解密、
        // 再按明文里的 conv 找会话。解密失败只丢这个数据报（源地址可伪造，不能成为关会话的依据）。
        byte[] datagram;
        int datagramLength;
        KcpAead sessionKey = null;
        if (sessionManager.isAeadEnabled()) {
            byte[] ciphertext = new byte[readable];
            content.getBytes(content.readerIndex(), ciphertext);
            int keyId = KcpAead.readKeyId(ciphertext, 0, readable);
            // keyId 冲突时可能有多个候选（PSK 或每会话密钥）；逐个尝试，解错钥匙会认证失败。
            javax.crypto.AEADBadTagException lastFailure = null;
            datagram = null;
            for (KcpAead candidate : sessionManager.resolveAeads(keyId)) {
                try {
                    datagram = candidate.decrypt(ciphertext, 0, readable);
                    sessionKey = candidate;
                    break;
                } catch (javax.crypto.AEADBadTagException e) {
                    lastFailure = e;
                }
            }
            if (datagram == null) {
                sessionManager.recordDroppedUndecryptableDatagram();
                if (!undecryptableReported) {
                    undecryptableReported = true;
                    EngineLogger.defaultLog.warn("<{}> 来自 {} 的数据报解不开，已丢弃（本端点要求 AEAD，keyId={}）：{}。"
                                    + "常见原因：客户端密钥/keyId 与引擎不一致、客户端在拿到每会话密钥之前就发包、"
                                    + "或明文客户端连了加密端点。累计量见 droppedUndecryptableDatagrams。",
                            LOG_TAG, peer, keyId,
                            lastFailure == null ? "没有该 keyId 对应的密钥" : lastFailure.getMessage());
                }
                return;
            }
            datagramLength = datagram.length;
        } else {
            // 【复用读缓冲】（P1-2）：Kcp.input 会把每个分段复制进 seg.data（见 Kcp.java 的
            // System.arraycopy），所以这里可以安全地复用同一块缓冲 —— 省掉每个数据报一次
            // new byte[readable]（1400B 量级）的分配。本处理器只挂一条 Channel 的管线，单线程。
            datagram = datagramBuffer(readable);
            content.getBytes(content.readerIndex(), datagram, 0, readable);
            datagramLength = readable;
        }

        if (datagramLength < 4) {
            // 连 conv 都读不出来：不可能是本协议的数据报。丢弃 + 计数，不关共享 Channel。
            sessionManager.recordDroppedMalformedMessage();
            return;
        }

        int conv = KcpConnection.readConv(datagram, 0, datagramLength);
        KcpSessionImpl session = sessionManager.sessionFor(peer, conv);
        if (session == null) {
            session = sessionManager.openSession((DatagramChannel) ctx.channel(), peer, conv);
            if (session == null) {
                // 被连接数 / IP 名单拒绝。KCP 没有“拒绝连接”能回给对端，只能丢掉。
                return;
            }
        }
        if (sessionKey != null) {
            // 出站用“解开这个数据报的那把钥匙”：keyId 冲突时也不会用错钥匙。
            session.setAeadKey(sessionKey);
        }

        // KCP 的 ACK 也是“对端还活着”的证据，所以每个合法数据报都刷新空闲计时
        // （裸 UDP 只在派发业务消息时刷新，因为那里没有 ACK 可看）。
        session.updateLatestRqstTimeNS();

        int now = KcpClock.nowMs();
        int inputResult;
        try {
            // 先推进时钟：RTT 采样用的是 current，而它只在 update 里更新（KCP 的调用约定）。
            session.tick(now);
            inputResult = session.input(datagram, datagramLength);
        } catch (Throwable t) {
            // 解析异常（理论上 input 只返回负数、不抛）：丢弃这个数据报，不关会话。
            sessionManager.recordDroppedMalformedMessage();
            if (session.markInvalidDropReported()) {
                EngineLogger.defaultLog.warn("<{}> 来自 {}（conv={}）的数据报解析失败，已丢弃（不关会话）",
                        LOG_TAG, peer, Integer.toUnsignedString(conv), t);
            }
            return;
        }
        if (inputResult != 0) {
            // conv 不匹配 / 长度越界 / 命令字非法：丢这个数据报。已经处理过的合法分段仍然生效。
            sessionManager.recordDroppedMalformedMessage();
            if (session.markInvalidDropReported()) {
                EngineLogger.defaultLog.warn("<{}> 来自 {}（conv={}）的数据报非法（结果码 {}），已丢弃："
                                + "可能是客户端组包错误，也可能是伪造源地址。KCP 不能因为一条坏数据报关连接 —— "
                                + "那正是伪造者想要的效果。",
                        LOG_TAG, peer, Integer.toUnsignedString(conv), inputResult);
            }
        }

        drainMessages(session, peer);

        // P1-2：入站可能产生了"待回 ACK"（或对端确认触发了新的可发窗口）。
        // 这里只挂任务、不立刻 flush —— 保持"ACK 搭响应便车"的既有优化（§二十二·九）。
        session.ensureScheduled();

        // 默认不在这里 flush：ACK 由业务响应（writeOutByteBuf 的任务）或 10ms 定时器带走。
        // 立刻 flush 会让 ACK 单独占一个数据报（实测每请求-响应 2 报，见 FLUSH_AFTER_INPUT）。
        if (FLUSH_AFTER_INPUT) {
            try {
                session.flush();
            } catch (Throwable t) {
                EngineLogger.defaultLog.warn("<{}> 向 {}（conv={}）发送 ACK/重传失败", LOG_TAG, peer,
                        Integer.toUnsignedString(conv), t);
            }
        }

        if (session.isDead()) {
            EngineLogger.defaultLog.warn("<{}> 来自 {}（conv={}）的 KCP 连接已死链（重传次数达到上限），"
                            + "关闭该会话；客户端需要重新建连", LOG_TAG, peer, Integer.toUnsignedString(conv));
            sessionManager.closeSessionAsync(session, SessionCloseReason.KCP_DEAD_LINK, 0);
        }
    }

    /**
     * 把 KCP 已经重组好的消息逐条取出来并处置。
     * <p>
     * <b>为什么用 {@code peekSize} 先判大小</b>：{@code recv} 在目标数组太小时返回 -3 且
     * <b>不消费</b>消息，直接循环会死等同一条消息。这里把超限消息整条读出来丢掉
     * （KCP 没有“丢弃下一条消息”的 API），并计数 —— 客户端的组帧错误必须可见。
     */
    private void drainMessages(KcpSessionImpl session, InetSocketAddress peer) {
        while (true) {
            int peek = session.peekSize();
            if (peek < 0) {
                return;
            }
            if (peek > maxMessageBytes) {
                byte[] discard = new byte[peek];
                session.receive(discard);
                sessionManager.recordDroppedMalformedMessage();
                if (session.markInvalidDropReported()) {
                    EngineLogger.defaultLog.warn("<{}> 来自 {} 的一条 KCP 消息有 {} 字节，超过上限 {}"
                                    + "（= {} + tcpInByteNumLimit），已丢弃。一条消息必须正好是一条引擎帧。",
                            LOG_TAG, peer, peek, maxMessageBytes,
                            ConfigConst.MESSAGE_BYTE_NUM_SIZE);
                }
                continue;
            }
            int length = session.receive(messageBuffer);
            if (length < 0) {
                return;
            }
            if (length > 0) {
                handleMessage(session, peer, messageBuffer, length);
            }
        }
    }

    /** 一条 KCP 消息 = 一条引擎帧。 */
    private void handleMessage(KcpSessionImpl session, InetSocketAddress peer, byte[] message, int length) {
        if (length < ConfigConst.MESSAGE_BYTE_NUM_SIZE + 1) {
            sessionManager.recordDroppedMalformedMessage();
            return;
        }
        byte msgType = message[ConfigConst.MESSAGE_BYTE_NUM_SIZE];

        // 认领帧不走通用派发：101/102 落到处理器表会抛异常（表长度只覆盖业务类型）。
        if (UdpClaimProtocol.isClaimType(msgType)) {
            handleClaimMessage(session, peer, message, length, msgType);
            return;
        }

        // 未认领的会话：业务消息整条丢弃（不回应答、不关会话）。判据与裸 UDP 完全一致：
        // 认领是 KCP 的唯一入口，忘了认领的表现是“什么都不通”，而不是“心跳正常、业务全丢”。
        if (!session.isValidated()) {
            sessionManager.recordDroppedUnclaimedMessage();
            if (session.markUnclaimedDropReported()) {
                EngineLogger.defaultLog.warn("<{}> 来自 {}（conv={}）的消息被丢弃：该 KCP 会话尚未认领"
                                + "（type={}）。KCP 通道必须先发认领帧（UDP_CLAIM，作为一条独立消息），"
                                + "凭证由可靠通道（TCP/WS）的业务登录通过 ServerContext.completeLogin 签发；"
                                + "未认领会话超过 kcp.claimTimeoutMS 后会被回收。",
                        LOG_TAG, peer, Integer.toUnsignedString(session.conv()), msgType);
            }
            return;
        }

        // 使用前校验（D5）：归属的可靠会话可能已经关了。事件路径只是加速，
        // 不变量必须由这里保证（事件走 submitDroppable，关服时允许丢弃）。
        if (!isReliableSessionAlive(session)) {
            sessionManager.recordDroppedOrphanedMessage();
            EngineLogger.defaultLog.warn("<{}> 来自 {}（conv={}）的消息被丢弃并关闭该会话：认领它的可靠会话"
                            + " sessionId={} 已经不在（type={}）。KCP 没有自己的登录，可靠通道是它的身份来源 —— "
                            + "客户端需要重新登录拿一张新票再认领。",
                    LOG_TAG, peer, Integer.toUnsignedString(session.conv()),
                    session.getClaimedReliableSessionIdKey(), msgType);
            sessionManager.closeSessionAsync(session, SessionCloseReason.RELIABLE_SESSION_CLOSED, 0);
            return;
        }

        ByteBuf frame = Unpooled.wrappedBuffer(message).slice(0, length);
        try {
            int remaining = AbstractInboundHandler.dispatchFramesOnly(server, sessionManager, LOG_TAG, session, frame);
            if (remaining > 0) {
                // 一条消息必须正好是一条帧；剩余字节说明客户端把两帧拼进了一条消息（或帧长写错）。
                sessionManager.recordDroppedMalformedMessage();
                if (session.markInvalidDropReported()) {
                    EngineLogger.defaultLog.warn("<{}> 来自 {}（conv={}）的一条 KCP 消息没有落在帧边界上"
                                    + "（还差 {} 字节）：已丢弃该消息（不关会话）。一条 KCP 消息必须正好是一条引擎帧。",
                            LOG_TAG, peer, Integer.toUnsignedString(session.conv()), remaining);
                }
            }
        } catch (Throwable t) {
            // 长度前缀非法 / 处理器抛异常：只丢这一条消息，不关会话（与裸 UDP 同一条判据）。
            sessionManager.recordDroppedMalformedMessage();
            if (session.markInvalidDropReported()) {
                EngineLogger.defaultLog.warn("<{}> 来自 {}（conv={}）的一条 KCP 消息无法处理，已丢弃（不关会话）",
                        LOG_TAG, peer, Integer.toUnsignedString(session.conv()), t);
            }
        } finally {
            frame.release();
        }
    }

    /**
     * 处置一条认领消息（形状与结果码与裸 UDP 完全一致，见 {@link UdpClaimProtocol}）。
     * <p>
     * <b>为什么失败也要回</b>：不回的话“认领被拒”与“网络不通”表现完全一样，
     * 客户端只能一律重新登录或死循环重试。结果码只有 1 字节，不泄漏任何东西。
     */
    private void handleClaimMessage(KcpSessionImpl session, InetSocketAddress peer, byte[] message,
            int length, byte msgType) {
        ByteBuf frame = Unpooled.wrappedBuffer(message).slice(0, length);
        try {
            if (!UdpClaimProtocol.isClaimFrame(frame)) {
                EngineLogger.defaultLog.warn("<{}> 来自 {}（conv={}）的消息是认领类（type={}）但形状不对，已丢弃"
                                + "（既不解析也不回应答，也不关会话）：认领帧必须是 [4字节长度][{}][1字节版本]"
                                + "[{}字节 token] 的 {} 字节，且独占一条 KCP 消息。",
                        LOG_TAG, peer, Integer.toUnsignedString(session.conv()), msgType,
                        com.zyd.game.engine.api.message.MessageTypes.UDP_CLAIM,
                        UdpClaimRegistry.TOKEN_BYTES, UdpClaimRegistry.CLAIM_FRAME_BYTES);
                return;
            }

            byte version = UdpClaimProtocol.versionOf(frame);
            if (version != UdpClaimProtocol.VERSION) {
                EngineLogger.defaultLog.warn("<{}> 来自 {}（conv={}）的认领帧协议版本是 {}，本服务端只支持 {}："
                                + "回 BAD_VERSION（不按当前版本静默处理）", LOG_TAG, peer,
                        Integer.toUnsignedString(session.conv()), version, UdpClaimProtocol.VERSION);
                replyClaimResult(session, peer, UdpClaimRegistry.ClaimResult.BAD_VERSION);
                return;
            }

            UdpClaimRegistry registry = server.getTransportManager().getUdpClaimRegistry();
            if (registry == null) {
                EngineLogger.defaultLog.error("<{}> 收到来自 {}（conv={}）的认领帧，但本引擎没有认领凭证登记表"
                                + "（内部不一致：KcpInboundHandler 只应由配了 KCP 端点的引擎创建）",
                        LOG_TAG, peer, Integer.toUnsignedString(session.conv()));
                return;
            }

            UdpClaimRegistry.Claim claim = registry.claim(UdpClaimProtocol.tokenOf(frame));
            if (claim.ok()) {
                session.setValidated();
                sessionManager.bindToReliableSession(session, claim.reliableSession());
                EngineLogger.defaultLog.info("<{}> 来自 {}（conv={}）的 KCP 会话认领成功（sessionId={}，"
                                + "归属可靠会话 sessionId={}）", LOG_TAG, peer,
                        Integer.toUnsignedString(session.conv()), session.getSessionIdKey(),
                        claim.reliableSession().getSessionIdKey());
            } else {
                EngineLogger.defaultLog.warn("<{}> 来自 {}（conv={}）的 KCP 会话认领失败：{}（会话保留，"
                                + "客户端应重新申请凭证而不是重放同一张票）", LOG_TAG, peer,
                        Integer.toUnsignedString(session.conv()), claim.result());
            }
            replyClaimResult(session, peer, claim.result());
        } finally {
            frame.release();
        }
    }

    /** 把认领结果写成 6 字节应答（作为一条独立的 KCP 消息）。 */
    private static void replyClaimResult(KcpSessionImpl session, InetSocketAddress peer,
            UdpClaimRegistry.ClaimResult result) {
        ByteBuf ack = UdpClaimProtocol.ackFrame(result);
        if (!session.writeOutByteBuf(ack, null)) {
            ack.release();
            EngineLogger.defaultLog.warn("<{}> 认领应答（{}）没能发给 {}：会话已经不可写", LOG_TAG, result, peer);
        }
    }

    /**
     * 入站异常：<b>只记日志，不关 Channel</b>（这条 DatagramChannel 是整个端点共享的）。
     */
    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        EngineLogger.defaultLog.error("<{}> 入站异常（不关共享 Channel）", LOG_TAG, cause);
    }

    /**
     * <b>使用前校验</b>：这条已认领的 KCP 会话，它归属的可靠会话还在不在（D5）。
     * <p>
     * 判据是“还在传输层的会话表里”（{@code TransportManager.getSession}），按
     * {@link SessionIdentifier} 的<b>值语义</b>匹配 —— 会话 id 被回收重用不会误判成“还活着”。
     * 没有归属时返回 {@code true}（入站路径不可达，不制造第二条拒绝路径）。
     */
    private boolean isReliableSessionAlive(KcpSessionImpl session) {
        SessionIdentifier reliable = session.getClaimedReliableSession();
        return reliable == null || server.getTransportManager().getSession(reliable) != null;
    }
}
