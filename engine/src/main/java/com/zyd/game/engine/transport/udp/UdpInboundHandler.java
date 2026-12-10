package com.zyd.game.engine.transport.udp;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.constants.ConfigConst;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.api.session.SessionCloseReason;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.transport.AbstractInboundHandler;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.DatagramPacket;

import java.net.InetSocketAddress;

/**
 * UDP 入站处理器：<b>源地址 → 会话</b>，然后复用引擎统一的分帧与派发。
 *
 * <h2>为什么它不继承 {@link AbstractInboundHandler}</h2>
 * 那个基类的前提是"会话能由 Channel 反查"（{@code getSession(ctx.channel())}）。
 * UDP 不满足：一条 {@link DatagramChannel} 服务<b>全部</b>对端，会话要由数据报的
 * <b>源地址</b>决定；而且基类的 {@code channelUnregistered} / {@code exceptionCaught}
 * 都建立在"Channel 与会话一对一"上 —— 对 UDP 来说，Channel 出问题意味着<b>整个端点</b>出问题，
 * 不是某个会话。所以这里只复用那件事：{@link AbstractInboundHandler#dispatchFramesOnly}
 * （切帧 + 派发只有一份实现）。
 *
 * <h2>分帧约定：数据报必须落在帧边界上，且<b>不跨数据报累积</b>（2026-10-14 拍板；2026-10-19 D8 改造）</h2>
 * 一个数据报里可以装 1..N 条<b>完整</b>的帧；出现"半截帧"时：
 * <ul>
 *   <li><b>不能</b>像 TCP 那样"等下一个数据报补齐" —— 裸 UDP 会丢包，
 *       丢一个数据报就会让之后所有字节错位，现象是"偶发解析出乱七八糟的消息"，
 *       而不是报错；</li>
 *   <li>所以处置是<b>丢弃这个数据报 + 计数</b>（{@code droppedMalformedDatagrams()}），
 *       <b>不关会话</b>。因为字节<b>不跨数据报留存</b>（累积器就是数据报本身），
 *       "丢弃"就是完整的处置：会话没有任何残留状态，下一个数据报从干净的边界开始。</li>
 * </ul>
 * <b>为什么"不关会话"是安全要求而不是宽容</b>（D8，engine 文档 §二十·八）：UDP 的源地址
 * <b>可以伪造</b>，而会话由源地址决定 —— 于是"一条坏数据报 → 关会话"就等于
 * <b>任何人一条包就能踢掉任意在线玩家</b>。旧实现有两条这样的路径（帧长非法、
 * 污染累积器让受害者的下一个合法包变半截帧），改造后两条都消失：
 * 前者只丢这一个数据报，后者<b>不可能发生</b>（字节不跨数据报）。
 * <p>
 * 客户端因此必须保证"一条消息不跨数据报"（这正是将来换成 KCP 之后才需要放开的能力）。
 *
 * <h2>未认领的会话：只放行认领帧（2026-10-16 接线，设计文档 D2/D3）</h2>
 * UDP 会话由数据报的源地址建立，<b>从不经过登录</b> —— 所以它天生不是"已验证"的。
 * 于是这里在通用分帧<b>之前</b>分出两条路：
 * <ul>
 *   <li>类型是 {@code UDP_CLAIM} / {@code UDP_CLAIM_ACK} → {@link #handleClaimDatagram}
 *       就地校验 token 并回应答（<b>永远不进分帧</b>：101/102 落到处理器表会抛异常并关掉会话）；</li>
 *   <li>会话<b>未认领</b>且类型不是认领帧 → <b>整包丢弃</b>（不喂累积器、不回应答、不关会话）。
 *       理由与"为什么不回应答"见 {@link #channelRead0} 的注释。</li>
 * </ul>
 * <b>判据一句话</b>：认领是 UDP 的<b>唯一入口</b>，没有例外（连心跳也要先认领）。
 * 这样"忘了认领"的表现是<b>什么都不通</b>，而不是"心跳正常、业务全被丢"。
 *
 * <h2>已认领的会话：使用前还要查"归属还在不在"（2026-10-16 接线，设计文档 D5）</h2>
 * 认领把这条 UDP 会话绑到了一条<b>可靠通道</b>会话上（那是玩家的身份来源）。那条会话可能
 * 后来关掉了（掉线 / 被踢 / 关服）—— 此时这条 UDP 会话<b>不该再能发业务消息</b>，
 * 否则"玩家已离线、操作还能到达业务"。处置：<b>丢包 + 计数 + 关这条会话</b>。
 * <p>
 * 它与 {@code UdpSessionManager} 订阅的 {@code SessionCloseEvent} 是<b>两层</b>：
 * 事件只是"早点释放资源"，而不变量由这里的现查保证 —— 事件走
 * {@code SessionRequestLane.submitDroppable}，<b>关服时允许丢弃</b>，
 * 只靠事件会 fail-open。判据与计数见 {@link #isReliableSessionAlive} 与
 * {@code UdpSessionManager.droppedOrphanedDatagrams()}。
 *
 * <h2>并发约定</h2>
 * 一个端点一个实例，只挂在<b>那一条</b> DatagramChannel 的管线上；Netty 把一条 Channel
 * 固定绑在一个 EventLoop 上，所以 {@code channelRead0} 不会并发（不标 {@code @Sharable}：
 * 这个实例本来就不该被多条 Channel 共享）。
 */
public class UdpInboundHandler extends SimpleChannelInboundHandler<DatagramPacket> {

    private static final String LOG_TAG = "UdpInboundHandler";

    private final GameServerEngine server;
    private final UdpSessionManager sessionManager;

    UdpInboundHandler(GameServerEngine server, UdpSessionManager sessionManager) {
        this.server = server;
        this.sessionManager = sessionManager;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
        InetSocketAddress peer = packet.sender();
        UdpSessionImpl session = sessionManager.sessionFor(peer);
        if (session == null) {
            session = sessionManager.openSession((DatagramChannel) ctx.channel(), peer);
            if (session == null) {
                // 被连接数 / IP 名单拒绝。UDP 没有"拒绝连接"能回给对端，只能丢掉这个数据报
                // （NewSessionHandler 已经打过告警，这里不重复刷日志）。
                return;
            }
        }

        ByteBuf content = packet.content();
        byte msgType = peekMessageType(content);

        // 认领帧（UDP_CLAIM / UDP_CLAIM_ACK）**不走通用分帧**，在这里就地处置。
        // 【为什么必须拦在分帧之前】处理器表是按 byte 索引的数组，长度 = EMessageHandler 里的最大类型 + 1
        // （= 5）；MessageHandlerFactory.getMessageHandler(101) 会抛 IllegalRequestTypeException，
        // 被下面的 catch 接住 → **关掉这个会话**。也就是说"客户端发一个认领帧"会变成
        // "客户端被踢"，而日志只看到一条 IllegalRequestTypeException。
        // 【为什么 102 也走这条路】102（UDP_CLAIM_ACK）是**服务端**发的，客户端发它是协议错误；
        // 但它同样会落到处理器表上抛异常 → 关会话，所以必须一起拦下。
        if (UdpClaimProtocol.isClaimType(msgType)) {
            handleClaimDatagram(session, peer, content, msgType);
            return;
        }

        // 未认领的会话：业务消息【整包丢弃】—— 不喂累积器、不进 actor、**不回应答**。
        // 【为什么是"整包丢弃"而不是"过滤掉那一帧"】AbstractInboundHandler.feedAndDispatch 的
        // 第一步就是 inByteBuffer.put(byteBuf)（无条件），所以"走通用分帧"就等于让**未认证的输入**
        // 影响会话状态（污染累积器还能踢掉这个会话，见 engine 文档 §二十·八）。
        // 【为什么不回应答】回了就是给**任意伪造源地址**回一个包（免费的回包触发器）。
        // 【为什么失败必须可见】忘了认领 = 什么都不通；若这里放行心跳，失败模式会变成
        // "心跳正常、业务全被丢"，那要难查得多（设计文档 D2 已否掉"放行心跳"这个方案）。
        if (!session.isValidated()) {
            sessionManager.recordDroppedUnclaimedDatagram();
            if (session.markUnclaimedDropReported()) {
                // 每个会话只打第一条：未认领的客户端是在跑循环，按帧打会刷屏。
                // 累计量由 UdpSessionManager.droppedUnclaimedDatagrams() 回答。
                EngineLogger.defaultLog.warn("<{}> 来自 {} 的数据报被丢弃：该 UDP 会话尚未认领"
                                + "（type={}）。UDP 通道必须先发认领帧（UDP_CLAIM），"
                                + "凭证由可靠通道（TCP/WS）的业务登录通过 ServerContext.completeLogin 签发；"
                                + "未认领会话超过 udp.claimTimeoutMS 后会被回收。",
                        LOG_TAG, peer, msgType);
            }
            return;
        }

        // 【使用前校验】D5 的不变量兜底：认领过不等于"还能用" —— 认领它的是另一条通道上的会话，
        // 而那条会话可能已经关了（玩家掉线），此时这条 UDP 会话不该再能发业务消息，
        // 否则"玩家已离线、操作还能到达业务"。
        // 【为什么不能只靠订阅 SessionCloseEvent】事件走 SessionRequestLane.submitDroppable，
        // 关服时允许丢弃 → 只靠事件会 fail-open（engine 文档 §二十·十）。
        // 【为什么在这里查而不是在 actor 里】这一层是"源地址 → 会话"的唯一入口，
        // 查在分帧之前，未通过的数据报连累积器都不碰（与未认领那条同一判据）。
        // 【为什么关会话而不是只丢这一包】归属已经没了、而且不会再回来（要重新登录拿新票），
        // 留着它只会占着会话表到空闲踢出；关掉之后对端下一个数据报会建新会话（未认领），
        // 失败模式立刻变成"未认领"这条可查的路径。
        if (!isReliableSessionAlive(session)) {
            sessionManager.recordDroppedOrphanedDatagram();
            EngineLogger.defaultLog.warn("<{}> 来自 {} 的数据报被丢弃并关闭该会话：认领它的可靠会话"
                            + " sessionId={} 已经不在（type={}）。UDP 没有自己的登录，可靠通道是它的身份来源 —— "
                            + "客户端需要重新登录拿一张新票再认领。",
                    LOG_TAG, peer, session.getClaimedReliableSessionIdKey(), msgType);
            sessionManager.closeSessionAsync(session, SessionCloseReason.RELIABLE_SESSION_CLOSED, 0);
            return;
        }

        int remaining;
        try {
            // 【为什么用"不累积"那条入口】D8：UDP 的累积器就是数据报本身。用会话级的持久累积器
            // 等于让**伪造源地址**能把字节写入别人的累积器，受害者下一个合法数据报就拼出半截帧 ——
            // 而旧实现对半截帧的处置是"关会话"，于是一条坏数据报就能踢掉任意玩家
            // （engine 文档 §二十·八）。wrap 之后字节不跨数据报留存，这条路径不存在。
            remaining = AbstractInboundHandler.dispatchFramesOnly(server, sessionManager, LOG_TAG, session, packet.content());
        } catch (Throwable t) {
            // 长度前缀非法（IllegalInByteNumException）、或处理器在处理这个数据报时抛异常：
            // 只丢**这个数据报**，绝不关会话。理由与上面同一条 —— 源地址可伪造，
            // 所以"一个数据报"不能成为关掉一条会话的依据；坏字节已经随数据报消失了，
            // 会话没有任何残留状态需要清理。
            sessionManager.recordDroppedMalformedDatagram();
            if (session.markInvalidDropReported()) {
                EngineLogger.defaultLog.warn("<{}> 来自 {} 的数据报被丢弃并已忽略（<b>不关会话</b>）："
                                + "这个数据报无法成帧或处理失败（可能是客户端组帧错误，也可能是伪造源地址）。"
                                + "裸 UDP 上不能用「丢一个数据报」当关闭会话的依据 —— 那正是伪造者想要的效果。"
                                + "同一会话后续的合法数据报照常服务。", LOG_TAG, peer, t);
            }
            return;
        }

        if (remaining > 0) {
            // 半截帧：这个数据报里有一条帧没凑齐。**丢弃它、计数、不关会话** ——
            // 字节没有跨数据报留存，所以"丢弃"就是完整的处置；受害者（或客户端）下一个数据报
            // 从干净的边界开始。旧实现关会话的代价是"一条坏包换一次掉线"。
            sessionManager.recordDroppedMalformedDatagram();
            if (session.markInvalidDropReported()) {
                EngineLogger.defaultLog.warn("<{}> 来自 {} 的数据报没有落在帧边界上（还差 {} 字节才凑成下一帧）："
                                + "已丢弃该数据报（<b>不关会话</b>）。裸 UDP 上不能等下一个数据报补齐 —— "
                                + "丢一个数据报会让后续字节全部错位；客户端必须保证一条消息不跨数据报。",
                        LOG_TAG, peer, remaining);
            }
        }
    }

    /**
     * 就地处置一个"认领类"数据报（类型 {@code UDP_CLAIM} / {@code UDP_CLAIM_ACK}）。
     *
     * <h2>它做的事</h2>
     * <ol>
     *   <li><b>形状不对 → 丢弃</b>（类型是 102、或数据报不是正好 22 字节）：<b>不关会话</b> ——
     *       客户端可能只是组帧写错，关掉它只会让排查方向跑到网络上；</li>
     *   <li><b>版本不是 {@link UdpClaimProtocol#VERSION} → 回 {@code BAD_VERSION}</b>：
     *       绝不按当前版本静默处理（否则"新客户端发的字段被当旧格式解析"，
     *       现象是"认领成功但后续全乱"）；</li>
     *   <li><b>其余 → 交给 {@link UdpClaimRegistry#claim} 校验 token</b>：成功则
     *       {@code setValidated()} + 记录归属，失败只回结果码。</li>
     * </ol>
     *
     * <h2>为什么"失败也要回"</h2>
     * 不回的话，"认领被拒"与"网络不通"的表现<b>完全一样</b>（都是业务消息超时），
     * 客户端只能一律重新登录或死循环重试。而结果码只有 1 字节、且区分
     * {@code EXPIRED} / {@code ALREADY_USED} 不泄漏任何东西（token 是 128 位随机，攻击者本来就猜不到）。
     * 反过来，<b>未认领会话的非认领数据报一律不回</b>（见 {@link #channelRead0}）——
     * 那才是反射放大器的入口。
     *
     * <h2>为什么"认领失败不关会话"</h2>
     * 客户端可能只是拿了一张过期凭证（例如登录后隔了很久才建 UDP 通道）—— 它应该<b>重新申请</b>
     * 而不是被踢下线。关会话的代价是"玩家要重连可靠通道"，而收益为零。
     */
    private void handleClaimDatagram(UdpSessionImpl session, InetSocketAddress peer, ByteBuf content, byte msgType) {
        if (!UdpClaimProtocol.isClaimFrame(content)) {
            // 覆盖两种情况：客户端发了 102（那是服务端的东西），或长度不是 22。
            // 打 WARN 不会刷屏：认领帧每个会话只有一条；真刷屏说明客户端在重发 ——
            // 那本身就是线索（见 UdpSessionManager 类注释里"被拒的对端每包都重走一次 checkSession"那个反例）。
            EngineLogger.defaultLog.warn("<{}> 来自 {} 的数据报是认领类（type={}）但形状不对，已丢弃"
                            + "（既不解析也不回应答，也不关会话）：认领帧必须是 [4字节长度][{}][1字节版本]"
                            + "[{}字节 token] 的 {} 字节，且独占一个数据报。",
                    LOG_TAG, peer, msgType, MessageTypes.UDP_CLAIM, UdpClaimRegistry.TOKEN_BYTES,
                    UdpClaimRegistry.CLAIM_FRAME_BYTES);
            return;
        }

        byte version = UdpClaimProtocol.versionOf(content);
        if (version != UdpClaimProtocol.VERSION) {
            EngineLogger.defaultLog.warn("<{}> 来自 {} 的认领帧协议版本是 {}，本服务端只支持 {}：回 BAD_VERSION"
                            + "（不按当前版本静默处理 —— 那会让“新客户端发的字段被当旧格式解析”）",
                    LOG_TAG, peer, version, UdpClaimProtocol.VERSION);
            replyClaimResult(session, peer, UdpClaimRegistry.ClaimResult.BAD_VERSION);
            return;
        }

        UdpClaimRegistry registry = server.getTransportManager().getUdpClaimRegistry();
        if (registry == null) {
            // 不可能发生：本处理器只由 UdpNettyEngine 创建，而配了 UDP 端点就必然建了登记表
            // （TransportManager.createUdpClaimRegistry）。所以这里失败要响亮 ——
            // 静默丢弃会让"客户端一直认领不上"完全无线索。
            EngineLogger.defaultLog.error("<{}> 收到来自 {} 的认领帧，但本引擎没有认领凭证登记表"
                            + "（内部不一致：UdpInboundHandler 只应由配了 UDP 端点的引擎创建）", LOG_TAG, peer);
            return;
        }

        UdpClaimRegistry.Claim claim = registry.claim(UdpClaimProtocol.tokenOf(content));
        if (claim.ok()) {
            // 置位"已验证"是这一步的全部意义：它是防线① 放行这条会话的唯一依据。
            session.setValidated();
            // 记录归属：凭证签发时就绑定了可靠会话，此刻不记下来就永远查不出"这条 UDP 会话属于谁"。
            // 除了会话上的字段，还建反向索引（可靠会话 → 本端点的 UDP 会话），
            // 好让"可靠通道断了"那条事件 O(1) 找到该关哪条会话（D5）。
            sessionManager.bindToReliableSession(session, claim.reliableSession());
            EngineLogger.defaultLog.info("<{}> 来自 {} 的 UDP 会话认领成功（sessionId={}，"
                            + "归属可靠会话 sessionId={}）", LOG_TAG, peer, session.getSessionIdKey(),
                    claim.reliableSession().getSessionIdKey());
        } else {
            EngineLogger.defaultLog.warn("<{}> 来自 {} 的 UDP 会话认领失败：{}（会话保留，"
                            + "客户端应重新申请凭证而不是重放同一张票）", LOG_TAG, peer, claim.result());
        }
        replyClaimResult(session, peer, claim.result());
    }

    /**
     * 把认领结果写成 6 字节应答回给对端。
     * <p>
     * <b>所有权</b>：{@link UdpClaimProtocol#ackFrame} 新建的缓冲，写出成功即交给 Netty
     * （由数据报写完后释放），写失败则必须在这里释放 —— 与
     * {@code SessionManager.sendResponseToSession} 同一处置。
     */
    private static void replyClaimResult(UdpSessionImpl session, InetSocketAddress peer,
                                         UdpClaimRegistry.ClaimResult result) {
        ByteBuf ack = UdpClaimProtocol.ackFrame(result);
        if (!session.writeOutByteBuf(ack, null)) {
            ack.release();
            EngineLogger.defaultLog.warn("<{}> 认领应答（{}）没能发给 {}：会话已经不可写", LOG_TAG, result, peer);
        }
    }

    /**
     * 入站异常：<b>只记日志，不关 Channel</b>。
     * <p>
     * 这条 DatagramChannel 是整个端点共享的，关掉它等于把该端点上的所有玩家一起断掉 ——
     * 而"某个会话的数据报有问题"和"端点坏了"是两件事。会话级的问题在
     * {@link #channelRead0} 里就地关那个会话。
     */
    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        EngineLogger.defaultLog.error("<{}> 入站异常（不关共享 Channel）", LOG_TAG, cause);
    }

    /**
     * <b>使用前校验</b>：这条已认领的 UDP 会话，它归属的那条可靠会话还在不在（D5）。
     * <p>
     * 判据是"还在传输层的会话表里"（{@code TransportManager.getSession}）而不是
     * "会话对象上的关闭标记"：会话表是"这条会话还能不能用"的唯一真相，而且按
     * {@code SessionIdentifier} 的<b>值语义</b>（id 加注册时间）匹配 —— 会话 id 被回收重用
     * 时不会把新会话误判成"就是它"。
     * <p>
     * <b>没有归属时返回 {@code true}</b>（放行）：那种情况在入站路径上不可达
     * （{@code isValidated()} 为真就说明认领成功过，而认领成功必然记下归属），
     * 真出现了也走"未认领"那条分支 —— 这里不制造第二条拒绝路径。
     *
     * @param session 已认领的 UDP 会话
     * @return {@code true} = 归属还在（放行）
     */
    private boolean isReliableSessionAlive(UdpSessionImpl session) {
        SessionIdentifier reliable = session.getClaimedReliableSession();
        return reliable == null || server.getTransportManager().getSession(reliable) != null;
    }

    /**
     * 窥探数据报里的消息类型字节（绝对读取，<b>不动 readerIndex</b>）。
     * <p>
     * 只在"通用分帧之前"用：分帧一旦跑起来，字节就已经进了会话的累积器
     * （{@code AbstractInboundHandler.feedAndDispatch} 的第一步），那时再按类型拒绝
     * 就晚了 —— 未认证的输入已经影响了会话状态。
     *
     * @param content 数据报内容
     * @return 类型字节；不足"长度前缀（{@code ConfigConst.MESSAGE_BYTE_NUM_SIZE}） + 1 字节"时
     *         返回 {@code -1}（这种数据报本来就会被分帧判成半截帧）
     */
    private static byte peekMessageType(ByteBuf content) {
        int index = content.readerIndex();
        if (content.readableBytes() < ConfigConst.MESSAGE_BYTE_NUM_SIZE + 1) {
            return -1;
        }
        return content.getByte(index + ConfigConst.MESSAGE_BYTE_NUM_SIZE);
    }
}
