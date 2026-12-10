package com.zyd.game.engine.transport;

import com.zyd.game.engine.transport.compression.CompressionConfig;
import com.zyd.game.engine.transport.tls.TlsConfig;
import com.zyd.game.engine.transport.udp.UdpConfig;
import com.zyd.game.engine.transport.kcp.KcpConfig;

/**
 * 一个监听端点的规格：<b>绑哪个端口</b> + <b>要不要 TLS</b> + <b>协议专属选项</b>。
 *
 * <h2>为什么要有这个类（2026-10-14）</h2>
 * 过去传输引擎的构造签名是 {@code (GameServerEngine, int port)}，端口是唯一的端点属性，
 * 引擎自己从配置里反查其余东西。TLS 一来就不够了：{@code wss} 需要证书、mTLS 需要信任根，
 * 而这些是<b>逐端点</b>的属性（同一个 JVM 里完全可能一个端点明文、一个端点加密）。
 * 再往后 UDP 与 KCP 的参数已经分别落在各自的 {@code udp} / {@code kcp} 块里
 * （2026-10-17）。
 * <p>
 * 所以现在把"端点规格"整体作为一个参数传进去，引擎<b>不再反查配置</b>：
 * 它拿到什么就跑什么。代价是构造签名变了（{@code TransportManager} 的反射与错误消息、
 * {@code BindAddressTest} 都跟着改），收益是以后加端点级选项只改这一个类。
 *
 * <h2>协议专属选项（2026-10-15 加 UDP）</h2>
 * {@link #udp()} 是 {@code transport.yaml} 里 {@code transportEngines[].udp} 那一段。
 * 只对 UDP 端点有意义 —— 配在 TCP / WebSocket 端点上会在<b>启动期失败</b>
 * （见 {@code TransportManager}），否则就是"配了不生效"，而 UDP 的配置形状与 TCP 端点
 * 看起来一模一样，光看配置文件分辨不出来。
 *
 * <h2>加密默认关闭</h2>
 * {@link #tls()} 为 {@code null} = <b>明文</b>。{@code transport.yaml} 里不写 {@code tls} 块
 * 就是这一种情况，也是默认值。判据见 {@link TlsConfig} 的类注释。
 *
 * <h2>不可变</h2>
 * 全字段 {@code final}，构造后只读 —— 引擎会在构造期读一次（建 {@code SslContext}），
 * 之后不再碰。无并发约定问题。
 *
 * @see AbstractTransportEngine
 * @see com.zyd.game.engine.transport.tls.TlsContextFactory
 */
public final class TransportEndpoint {

    /** 诊断用的端点标识，例如 {@code transportEngines[0]}。只出现在日志与异常消息里。 */
    private final String label;

    /** 监听端口；{@code 0} = 由 OS 分配临时端口。 */
    private final int port;

    /** TLS 配置；{@code null} = 该端点跑明文（默认）。 */
    private final TlsConfig tls;

    /**
     * UDP 端点的选项；{@code null} = 没写 {@code udp} 块（各项用自动值）。
     * <p>
     * 只有 UDP 端点该有它；配在别的端点上由 {@code TransportManager} 在启动期拒绝。
     */
    private final UdpConfig udp;

    /**
     * KCP 端点的选项；{@code null} = 没写 {@code kcp} 块（各项用默认值）。
     * <p>
     * 只有 KCP 端点该有它；配在别的端点上由 {@code TransportManager} 在启动期拒绝。
     */
    private final KcpConfig kcp;

    /**
     * 出站压缩配置；{@code null} = 没写 {@code compression} 块 = 不压缩（默认）。
     * <p>
     * <b>它只管出站</b>：服务端永远能收压缩帧（入站解压不受此开关控制）。
     * 见 {@link CompressionConfig}。
     */
    private final CompressionConfig compression;

    public TransportEndpoint(String label, int port, TlsConfig tls, UdpConfig udp, KcpConfig kcp) {
        this(label, port, tls, udp, kcp, null);
    }

    /**
     * @param compression 出站压缩配置；{@code null} = 关闭（默认）
     */
    public TransportEndpoint(String label, int port, TlsConfig tls, UdpConfig udp, KcpConfig kcp,
            CompressionConfig compression) {
        this.label = label;
        this.port = port;
        this.tls = tls;
        this.udp = udp;
        this.kcp = kcp;
        this.compression = compression;
    }

    /** 诊断用标识（{@code transportEngines[0]} / {@code 默认（未配置 transportEngines）}）。 */
    public String label() {
        return label;
    }

    public int port() {
        return port;
    }

    /** TLS 配置；{@code null} = 明文。 */
    public TlsConfig tls() {
        return tls;
    }

    /**
     * UDP 端点的选项；{@code null} = 没写 {@code udp} 块。
     * <p>
     * <b>只有 UDP 引擎会读它</b>（{@code UdpNettyEngine} 的构造器）；别的引擎拿到非空值
     * 说明配置放错了端点 —— 那由 {@code TransportManager} 在启动期拒绝，不会静默忽略。
     */
    public UdpConfig udp() {
        return udp;
    }

    /**
     * KCP 端点的选项；{@code null} = 没写 {@code kcp} 块。
     * <p>
     * <b>只有 KCP 引擎会读它</b>（{@code KcpNettyEngine} 的构造器）；别的引擎拿到非空值
     * 说明配置放错了端点 —— 那由 {@code TransportManager} 在启动期拒绝，不会静默忽略。
     */
    public KcpConfig kcp() {
        return kcp;
    }

    /** 本端点是否要加密。{@code false} 是默认值。 */
    public boolean isTlsEnabled() {
        return tls != null;
    }

    /** 出站压缩配置；{@code null} = 不压（默认）。 */
    public CompressionConfig compression() {
        return compression;
    }

    /**
     * 本端点是否<b>启用出站压缩</b>（{@code compression.enabled: true}）。
     * <p>
     * 注意它<b>不影响入站</b>：压缩请求永远能被解开，与这个开关无关。
     */
    public boolean isCompressionEnabled() {
        return compression != null && compression.enabled();
    }

    @Override
    public String toString() {
        return "TransportEndpoint{label=" + label + ", port=" + port
                + ", tls=" + (tls == null ? "(明文)" : tls)
                + ", udp=" + (udp == null ? "(未配置)" : udp)
                + ", kcp=" + (kcp == null ? "(未配置)" : kcp) + "}";
    }
}
