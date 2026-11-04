package com.zyd.game.engine.transport.udp;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.constants.ConfigConst;
import com.zyd.game.engine.transport.NettyDatagramTransportEngine;
import com.zyd.game.engine.transport.TransportEndpoint;
import com.zyd.game.engine.transport.tls.TlsContextFactory;

import io.netty.channel.ChannelHandler;

/**
 * <b>裸 UDP</b> 传输引擎：一个端点一条 {@code DatagramChannel}，服务<b>全部</b>对端。
 *
 * <h2>它是什么 / 不是什么</h2>
 * 这是"<b>无可靠性</b>的 UDP"：不重传、不排序、不做拥塞控制，也没有 KCP 那层可靠层
 * （可靠有序的帧同步请用 {@code transport.kcp.KcpNettyEngine}，它是另一条独立端点）。
 * 它的用途是"追速度的那条路"：局域网的实时同步、状态同步、压测基线。
 * <p>
 * <b>浏览器连不上它</b>：H5 不能开原始 UDP，网页端的实时通道只能走 WebSocket（+TLS）；
 * 浏览器侧将来唯一的 UDP 是 WebTransport/QUIC。所以"要支持 H5"不是选 UDP 的理由。
 *
 * <h2>会话模型（与 TCP 的根本差别）</h2>
 * 会话由数据报的<b>源地址</b>决定（{@link UdpSessionManager}），一个对端地址一个会话；
 * 一条 Channel 服务全部对端，所以<b>关一个会话绝不关 Channel</b>
 * （见 {@link UdpSessionImpl#closeTransport()}）。会话的消失只体现在会话表里 ——
 * 裸 UDP 本来就没有"断开"这个信号，回收靠<b>空闲检测</b>（与 TCP 同一套配置，
 * 不新增配置键）。
 *
 * <h2>分帧：一个数据报必须落在帧边界上，且<b>不跨数据报累积</b></h2>
 * 一个数据报里可以装 1..N 条完整帧；出现半截帧 → <b>丢弃这个数据报 + 计数，不关会话</b>
 * （累积器就是数据报本身，见 {@code AbstractInboundHandler.dispatchFramesOnly}）。
 * 为什么"不关会话"是<b>安全要求</b>（源地址可伪造 → 一条坏包不能成为关会话的依据）
 * 写在 {@link UdpInboundHandler} 的类注释里 —— 那里是唯一详细版。
 *
 * <h2>构造签名与端口</h2>
 * 与另外两条传输一致：{@code public (GameServerEngine, TransportEndpoint)}，由
 * {@code TransportManager} 按 {@code transport.yaml} 的 {@code transportEngines} 反射创建。
 * 端口与 {@code udp} 块都来自那个端点对象。
 *
 * <h2>并发约定</h2>
 * 与 {@code AbstractTransportEngine} 一致：构造期只读配置并解析
 * {@link #resolveMaxDatagramBytes}（<b>在这里失败</b>，那时一个端口都还没绑），
 * 之后 {@code bind()} 只在 {@code execute()} 里跑一次。
 *
 * @see UdpInboundHandler
 * @see UdpSessionManager
 * @see UdpConfig
 */
public class UdpNettyEngine extends NettyDatagramTransportEngine {

    private final UdpSessionManager udpSessionManager;

    /** 本端点的"登录到认领之间的窗口"（毫秒），解析自 {@code udp.claimTimeoutMS}。 */
    private final int claimTimeoutMS;

    public UdpNettyEngine(GameServerEngine server, TransportEndpoint endpoint) {
        // TLS 一律不声明 ALPN：裸 UDP 是明文，而且 ALPN 是 TLS 层的东西
        // （将来"UDP 加密"走的是 AEAD over KCP，不是 TLS over UDP）。
        super(server, new UdpSessionManager(server, resolveClaimTimeoutMS(endpoint)), "UdpNettyEngine", endpoint,
                TlsContextFactory.NO_ALPN, resolveMaxDatagramBytes(server, endpoint),
                resolveReusePort(endpoint), resolveGro(endpoint));
        this.udpSessionManager = (UdpSessionManager) this.sessionManager;
        // 从会话管理器取值（而不是再解析一次）：两者必须是同一个数 ——
        // 它同时是"凭证有效期"（引擎级，取各端点最小值）与"未认领会话的回收超时"（逐端点），
        // 两次独立解析会让"改了一处忘了另一处"变成静默不一致。
        this.claimTimeoutMS = udpSessionManager.claimTimeoutMS();
    }

    /**
     * 解析 {@code udp.reusePort}：{@code null} / {@code false} = 不开；{@code true} = 开，
     * 且<b>必须是 epoll</b>（否则启动期失败，见 {@code NettyDatagramTransportEngine#requireEpollFor}）。
     */
    static boolean resolveReusePort(TransportEndpoint endpoint) {
        UdpConfig udp = endpoint.udp();
        boolean requested = udp != null && Boolean.TRUE.equals(udp.getReusePort());
        if (requested) {
            requireEpollFor(endpoint, "udp.reusePort", "同一端口绑多条 DatagramChannel，把收包摊到多核");
        }
        return requested;
    }

    /**
     * 解析 {@code udp.gro}：{@code null} / {@code false} = 不开；{@code true} = 开，
     * 且<b>必须是 epoll</b>（否则启动期失败）。
     */
    static boolean resolveGro(TransportEndpoint endpoint) {
        UdpConfig udp = endpoint.udp();
        boolean requested = udp != null && Boolean.TRUE.equals(udp.getGro());
        if (requested) {
            requireEpollFor(endpoint, "udp.gro", "一次读返回多个数据报，减少 syscall");
        }
        return requested;
    }

    @Override
    public UdpSessionManager getSessionManager() {
        return udpSessionManager;
    }

    /**
     * 本端点的"登录到认领之间的窗口"（毫秒）。
     * <p>
     * 给两处用：① 认领凭证的有效期（引擎级的 {@code UdpClaimRegistry} 取所有 UDP 端点的
     * <b>最小值</b> —— 判据是"凭证活得比未认领会话的窗口更久没有意义"）；
     * ② 未认领会话的回收超时（{@code UdpSessionManager} 覆写
     * {@code SessionManager.validateTimeoutMS()}）。
     */
    public int claimTimeoutMS() {
        return claimTimeoutMS;
    }

    @Override
    protected ChannelHandler createChannelInitializer() {
        return new UdpInboundHandler(server, udpSessionManager);
    }

    /**
     * 解析本端点单个数据报的接收上限（字节），并在<b>启动期</b>拒绝截断合法消息的取值。
     *
     * <p>
     * <b>自动值 = {@code 4 + tcpInByteNumLimit}</b>：一个合法的最大帧是
     * {@code [4字节长度][1字节类型][消息体]}，消息体上限由 {@code tcpInByteNumLimit} 管，
     * 所以接收缓冲至少要能装下 {@code 4 + 那个上限}。小于它<b>必然</b>截断合法消息
     * （内核把数据报截断，Netty 不报错），所以这里是启动期抛
     * {@link IllegalStateException}，而不是"记一条告警然后照跑"——
     * 照跑的后果是"某些消息偶发收不到"，排查方向会跑到业务层去。
     *
     * <p>
     * <b>为什么用 {@code MESSAGE_BYTE_NUM_SIZE} 而不是写死 4</b>：长度前缀的宽度是协议约定，
     * 将来若改成 2 字节前缀，这里跟着改一处即可（写死 4 就会静默少算）。
     *
     * @param server   运行时门面（取 {@code tcpInByteNumLimit}）
     * @param endpoint 本端点规格（取 {@code udp.maxDatagramBytes}；{@code udp} 为
     *                 {@code null} 表示没写那一段 → 用自动值）
     * @return 非负的接收上限（字节）
     */
    static int resolveMaxDatagramBytes(GameServerEngine server, TransportEndpoint endpoint) {
        int auto = ConfigConst.MESSAGE_BYTE_NUM_SIZE + server.getConfig().getTCPInByteNumLimit();
        UdpConfig udp = endpoint.udp();
        Integer configured = udp == null ? null : udp.getMaxDatagramBytes();
        if (configured == null || configured <= 0) {
            return auto;
        }
        if (configured < auto) {
            throw new IllegalStateException("<UdpNettyEngine> " + endpoint.label()
                    + " 的 udp.maxDatagramBytes=" + configured + " 小于自动值 " + auto
                    + "（= " + ConfigConst.MESSAGE_BYTE_NUM_SIZE + " + engine.yaml 的 tcpInByteNumLimit="
                    + server.getConfig().getTCPInByteNumLimit() + "）："
                    + "小于它必然截断合法消息（内核把数据报截断，Netty 不报错，"
                    + "表现是发大消息的对端被当成半截帧丢弃）。请调大到 >= " + auto + " 或删掉这一项。");
        }
        return configured;
    }

    /**
     * 解析本端点的"登录到认领之间的窗口"（毫秒），并在<b>启动期</b>拒绝非正数。
     *
     * <p>
     * <b>为什么非正数必须报错而不是回落到默认值</b>：它同时是"凭证有效期"与"未认领会话的
     * 回收超时"。配成 0 的人想表达"立刻失效"，静默按 5s 跑会让这条安全参数看起来生效了、
     * 实际宽了 5 秒 —— 而没有任何报错。这一条与 {@code maxDatagramBytes} 小于自动值时
     * 抛异常的判据完全一致：<b>能静默变宽的安全参数，必须在启动期挡住。</b>
     *
     * @param endpoint 本端点规格（取 {@code udp.claimTimeoutMS}；{@code udp} 为 {@code null}
     *                 或该项没写 → 用 {@link UdpConfig#DEFAULT_CLAIM_TIMEOUT_MS}）
     * @return 正数（毫秒）
     */
    static int resolveClaimTimeoutMS(TransportEndpoint endpoint) {
        UdpConfig udp = endpoint.udp();
        Integer configured = udp == null ? null : udp.getClaimTimeoutMS();
        if (configured == null) {
            return UdpConfig.DEFAULT_CLAIM_TIMEOUT_MS;
        }
        if (configured <= 0) {
            throw new IllegalStateException("<UdpNettyEngine> " + endpoint.label()
                    + " 的 udp.claimTimeoutMS=" + configured + " 必须为正数。"
                    + "它同时是「认领凭证的有效期」与「未认领会话的回收超时」："
                    + "静默按默认值 " + UdpConfig.DEFAULT_CLAIM_TIMEOUT_MS + "ms 跑，会让这条"
                    + "安全参数看起来生效了、实际宽了 " + UdpConfig.DEFAULT_CLAIM_TIMEOUT_MS + "ms。"
                    + "请改成正数（默认 " + UdpConfig.DEFAULT_CLAIM_TIMEOUT_MS + "）或删掉这一项。");
        }
        return configured;
    }
}
