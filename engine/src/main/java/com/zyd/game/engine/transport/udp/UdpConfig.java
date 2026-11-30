package com.zyd.game.engine.transport.udp;

/**
 * 一个 UDP 端点的选项（{@code transport.yaml} 里 {@code transportEngines[].udp} 那一段的
 * YAML 形状）。
 *
 * <h2>为什么是独立的块而不是散在端点上的键</h2>
 * 与 {@code tls} 块同一个理由：<b>协议专属的选项放在以协议命名的块里</b>，
 * 读配置的人一眼能看出"这条只对 UDP 端点有意义"。KCP 的参数有自己的
 * {@code kcp} 块（见 {@code transport.kcp.KcpConfig}）—— 两条协议参数不同，
 * 共用一段会让"配了不生效"变成常态。
 *
 * <h2>加密默认关闭</h2>
 * 本类<b>没有任何加密选项</b>：裸 UDP 端点是明文。加密（AEAD over KCP）是后面的事，
 * 而且按全仓约定同样<b>默认关闭</b>（见 {@code TlsConfig} 的类注释）。
 *
 * <h2>并发约定</h2>
 * 纯数据对象，由 SnakeYAML 在配置加载期单线程填充，之后只读（引擎构造期读一次）。
 */
public class UdpConfig {

    /**
     * 单个数据报的接收上限（字节）。{@code null} / 非正数 = <b>自动</b>。
     * <p>
     * <b>自动值 = 4 + {@code tcpInByteNumLimit}</b>：一个"合法的最大帧"是
     * {@code [4字节长度][1字节类型][消息体]}，而消息体上限由 {@code tcpInByteNumLimit} 管，
     * 所以接收缓冲必须能装下 4 + 那个上限 —— <b>否则合法的消息会被静默截断</b>
     * （UDP 超长数据报的多余字节会被丢弃，接收端只看到前半截）。
     * 这条约束在启动期校验（见 {@code TransportManager}），不留给运行时。
     * <p>
     * 调大它的场景：想让一个数据报装多条消息（批量发送）或者装比单条消息更大的块。
     * 调小它（到自动值以下）<b>会被启动期拒绝</b> —— 那必然截断合法消息。
     * <p>
     * 与 MTU 的关系：一个数据报超过路径 MTU 会被 IP 层分片，丢一片整包就废了。
     * 公网部署时把它压到 ~1200 以内更稳；局域网压测可以放大。
     */
    private Integer maxDatagramBytes;

    /**
     * "登录后必须在多久内完成 UDP 认领"（毫秒）。{@code null} / 非正数 = 用
     * {@link #DEFAULT_CLAIM_TIMEOUT_MS}。
     * <p>
     * <b>它管两件事，而且必须是同一个值</b>：
     * <ol>
     *   <li><b>认领凭证的有效期</b>：签发的凭证超过它就失效（{@code UdpClaimRegistry}）；</li>
     *   <li><b>未认领会话的回收超时</b>：建了会话却没在它之内完成认领 → 关掉
     *       （{@code UdpSessionManager} 覆写 {@code SessionManager.validateTimeoutMS()}）。</li>
     * </ol>
     * 两者语义相同（"登录到认领之间的窗口"），所以只有一个键 —— 分成两个键必然有人只配一个，
     * 而漏配的那个不会有任何报错。
     * <p>
     * <b>默认 5s 的前提</b>：正常路径是"登录响应到达 → 客户端<b>立刻</b>发认领帧"，1 个 RTT
     * （公网 &lt; 300ms），5s 有 ~16 倍余量。若客户端在登录后才建立 UDP 通道、中间还夹了资源
     * 加载，5s 会偏紧 → 调大到 10~30s。<b>调大的代价是"伪造源地址的人能占更久的未认领会话"</b>。
     * <p>
     * <b>配了必须为正数</b>：非正数在启动期被 {@code UdpNettyEngine} 拒绝并点名端点 ——
     * 静默按默认值跑会让"我把凭证有效期调成 0 想立刻失效"变成"其实是 5 秒"。
     */
    private Integer claimTimeoutMS;

    /** {@code udp.claimTimeoutMS} 不写时的取值（毫秒）。理由见 {@link #claimTimeoutMS}。 */
    public static final int DEFAULT_CLAIM_TIMEOUT_MS = 5000;

    /**
     * 是否允许<b>同一端口绑多条 DatagramChannel</b>（{@code SO_REUSEPORT}）。
     * <p>
     * {@code null} / {@code false} = 不开（默认）。{@code true} = 开。
     * <p>
     * <b>它解决什么</b>：一条 DatagramChannel 只有一个 EventLoop 线程在读，
     * 单端点的收包上限就被一个线程钉住（实测 KCP 单端点 22~25k 往返/秒、与连接数无关）。
     * 开 {@code SO_REUSEPORT} 之后可以起多个<b>同端口</b>的端点，内核按四元组把数据报分流到
     * 各自的 socket，于是"一个端口吃多核"，而客户端<b>不需要</b>知道有多个端口。
     * 这是"多端点"（不同端口）之外的另一条路：多端点要求客户端分片或改配置，
     * 本选项对客户端完全透明。
     * <p>
     * <b>只在 Linux/epoll 上有效</b>（内核 3.9+）。配了却跑不上 epoll 时
     * <b>启动期失败</b>并点名端点 —— 静默忽略会让"我开了 reusePort"变成一句假前提，
     * 而表现只是"还是只有一个线程在收"。
     * <p>
     * <b>与端口冲突校验的关系</b>：{@code TransportManager} 默认拒绝两个端点配同一个端口；
     * 只有当<b>同端口的所有端点</b>都写了 {@code reusePort: true} 时才放行
     * （否则就是"两个引擎抢一个端口"，bind 时报 Address already in use，看不出是配置问题）。
     */
    private Boolean reusePort;

    /**
     * 是否开启内核的 <b>UDP_GRO</b>（Linux 4.18+）：一次读调用返回多个数据报。
     * <p>
     * {@code null} / {@code false} = 不开（默认）。{@code true} = 开。
     * <p>
     * <b>它解决什么</b>：不开时每个数据报一次 syscall，收包线程的时间大量花在内核边界上；
     * 开之后内核把同一批到达的数据报聚合起来，一次读拿走多个 —— 直接抬高单线程收包上限。
     * Netty 会把聚合结果还原成多个 {@code DatagramPacket}，所以<b>上层看到的仍是
     * "一个数据报一条消息"</b>，不需要改协议。
     * <p>
     * <b>只在 Linux/epoll 上有效</b>；配了却跑不上 epoll 时<b>启动期失败</b>（与 {@link #reusePort} 同一条判据）。
     * <p>
     * <b>为什么 KCP 端点没有这个键</b>：KCP 的状态机对"一次读收到多少"敏感（它的
     * {@code input} 按数据报边界推进），GRO 聚合虽然被 Netty 拆分了，但那条路径没有被本仓库
     * 实测过 —— 在没验证之前不给它开口子，比给了之后让人以为能用更安全。
     */
    private Boolean gro;

    public Integer getMaxDatagramBytes() {
        return maxDatagramBytes;
    }

    public void setMaxDatagramBytes(Integer maxDatagramBytes) {
        this.maxDatagramBytes = maxDatagramBytes;
    }

    public Integer getClaimTimeoutMS() {
        return claimTimeoutMS;
    }

    public void setClaimTimeoutMS(Integer claimTimeoutMS) {
        this.claimTimeoutMS = claimTimeoutMS;
    }

    public Boolean getReusePort() {
        return reusePort;
    }

    public void setReusePort(Boolean reusePort) {
        this.reusePort = reusePort;
    }

    public Boolean getGro() {
        return gro;
    }

    public void setGro(Boolean gro) {
        this.gro = gro;
    }

    @Override
    public String toString() {
        return "UdpConfig{maxDatagramBytes=" + maxDatagramBytes
                + ", claimTimeoutMS=" + claimTimeoutMS
                + ", reusePort=" + reusePort
                + ", gro=" + gro + "}";
    }
}
