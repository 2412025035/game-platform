package com.zyd.game.engine.transport.kcp;

/**
 * 一个 KCP 端点的选项（{@code transport.yaml} 里 {@code transportEngines[].kcp} 那一段的
 * YAML 形状）。
 *
 * <h2>为什么是独立的块</h2>
 * 与 {@code udp} / {@code tls} 块同一个理由：<b>协议专属的选项放在以协议命名的块里</b>。
 * 这个块只对 {@code KcpNettyEngine} 端点有意义；配在别的端点上会在启动期失败
 * （{@code TransportManager} 校验），不会静默忽略。
 *
 * <h2>默认值 = “追延迟”的那一档</h2>
 * 不写这个块时用 {@link KcpParameters} 的默认值：{@code nodelay=1, interval=10,
 * fastResend=2, noCongestionControl=1}。判据：KCP 在本仓库的用途是<b>帧同步</b>
 * （要求可靠有序、且延迟要低），不是批量传输；批量传输应该走 TCP。
 *
 * <h2>加密默认关闭</h2>
 * 本类<b>没有任何加密选项</b>：KCP 端点是明文。AEAD over KCP 是后面的事，按全仓约定同样
 * <b>默认关闭</b>。{@code tls} 块配在 KCP 端点上会启动期失败（TLS 只在 TCP/WS 上生效）。
 *
 * <h2>并发约定</h2>
 * 纯数据对象，由 SnakeYAML 在配置加载期单线程填充，之后只读（引擎构造期读一次）。
 */
public class KcpConfig {

    /**
     * 单个 KCP 分段的 MTU（字节）；{@code null} = {@link KcpParameters#DEFAULT_MTU}。
     * <p>
     * <b>它同时决定接收缓冲</b>：一个 KCP 分段不会超过 MTU，所以 DatagramChannel 的接收上限
     * 就按它设。配得比路径 MTU 大会被 IP 分片，丢一片整包作废。
     */
    private Integer mtu;

    /** 0 = 普通模式（RTO 下限 100ms）；1 = 无延迟（30ms）；2 = 更激进的重传步长。 */
    private Integer nodelay;

    /** 内部刷新间隔（毫秒），必须在 [10, 5000] 内；越小越跟手、CPU 越高。 */
    private Integer interval;

    /** 快速重传阈值（0 = 关闭）。默认 2：同一分段被两个更晚的 ACK 跳过就立刻重传。 */
    private Integer fastResend;

    /** 1 = 关闭拥塞控制（游戏/局域网常用）；0 = 启用。 */
    private Integer noCongestionControl;

    /** 发送窗口（分段数）。 */
    private Integer sndWnd;

    /** 接收窗口（分段数）；KCP 要求 {@code >= 128}，小于它会在启动期失败。 */
    private Integer rcvWnd;

    /**
     * “登录后必须在多久内完成 KCP 认领”（毫秒）；{@code null} = 5000。
     * <p>
     * 语义与 {@code udp.claimTimeoutMS} <b>完全相同</b>（同一个 {@code UdpClaimRegistry} 管凭证）：
     * 它同时是凭证有效期与未认领会话的回收超时。非正数在启动期失败。
     */
    private Integer claimTimeoutMS;

    /**
     * AEAD 加密块；{@code null} = <b>明文</b>（默认）。
     * <p>
     * 配了它就必须生效：缺 {@code key}、hex 非法、长度不对都会在<b>启动期失败</b>并点名
     * {@code kcp.aead.key} —— 绝不静默退回明文（那等于“以为加密了、其实在传明文”）。
     */
    private AeadConfig aead;

    /**
     * 是否允许<b>同一端口绑多条 DatagramChannel</b>（{@code SO_REUSEPORT}）。
     * <p>
     * {@code null} / {@code false} = 不开（默认）。{@code true} = 开。
     * <p>
     * <b>与 {@code --kcp-endpoints} 的关系</b>：那个选项开的是"多个<b>不同端口</b>的端点"
     * （客户端要分别连，或由压测端按端点分发）；本选项开的是"多个端点<b>同端口</b>"，
     * 内核按四元组分流，客户端只认一个端口。两条路都能把单线程上限摊到多核，
     * 区别在"客户端要不要知道"。
     * <p>
     * <b>只在 Linux/epoll 上有效</b>（内核 3.9+）。配了却跑不上 epoll 时<b>启动期失败</b>
     * 并点名端点 —— 静默忽略会让"我开了 reusePort"变成一句假前提。
     * <p>
     * <b>本类没有 {@code gro}</b>：KCP 的状态机按数据报边界推进，UDP_GRO 的聚合路径在本仓库
     * 没有实测过，所以不给它开口子（理由见 {@code UdpConfig#gro}）。
     */
    private Boolean reusePort;

    public Integer getMtu() {
        return mtu;
    }

    public void setMtu(Integer mtu) {
        this.mtu = mtu;
    }

    public Integer getNodelay() {
        return nodelay;
    }

    public void setNodelay(Integer nodelay) {
        this.nodelay = nodelay;
    }

    public Integer getInterval() {
        return interval;
    }

    public void setInterval(Integer interval) {
        this.interval = interval;
    }

    public Integer getFastResend() {
        return fastResend;
    }

    public void setFastResend(Integer fastResend) {
        this.fastResend = fastResend;
    }

    public Integer getNoCongestionControl() {
        return noCongestionControl;
    }

    public void setNoCongestionControl(Integer noCongestionControl) {
        this.noCongestionControl = noCongestionControl;
    }

    public Integer getSndWnd() {
        return sndWnd;
    }

    public void setSndWnd(Integer sndWnd) {
        this.sndWnd = sndWnd;
    }

    public Integer getRcvWnd() {
        return rcvWnd;
    }

    public void setRcvWnd(Integer rcvWnd) {
        this.rcvWnd = rcvWnd;
    }

    public Integer getClaimTimeoutMS() {
        return claimTimeoutMS;
    }

    public void setClaimTimeoutMS(Integer claimTimeoutMS) {
        this.claimTimeoutMS = claimTimeoutMS;
    }

    public AeadConfig getAead() {
        return aead;
    }

    public void setAead(AeadConfig aead) {
        this.aead = aead;
    }

    public Boolean getReusePort() {
        return reusePort;
    }

    public void setReusePort(Boolean reusePort) {
        this.reusePort = reusePort;
    }

    @Override
    public String toString() {
        return "KcpConfig{mtu=" + mtu + ", nodelay=" + nodelay + ", interval=" + interval
                + ", fastResend=" + fastResend + ", noCongestionControl=" + noCongestionControl
                + ", sndWnd=" + sndWnd + ", rcvWnd=" + rcvWnd
                + ", claimTimeoutMS=" + claimTimeoutMS
                + ", aead=" + (aead == null ? "(明文)" : aead) + "}";
    }

    /**
     * {@code kcp.aead} 块的 YAML 形状。
     *
     * <h2>key 的格式</h2>
     * <b>64 个十六进制字符</b>（32 字节 = AES-256）。不写 {@code 0x} 前缀、不要空格 ——
     * 解析失败会在启动期抛并指出这个键。
     *
     * <h2>keyId</h2>
     * 线上明文头里的密钥标识（默认 1）。将来“登录成功后在 TLS 通道上下发会话密钥”时，
     * 每条会话的密钥会有自己的 keyId；现在只配 PSK 时它只是“这把钥匙的编号”。
     */
    public static class AeadConfig {

        /** 32 字节密钥的 hex 文本（64 个字符）。 */
        private String key;

        /** 密钥标识；{@code null} = {@link KcpAead#DEFAULT_KEY_ID}。 */
        private Integer keyId;

        /**
         * 是否启用<b>每会话密钥</b>（2026-10-17 加）；{@code null} / {@code false} = 只用 PSK。
         * <p>
         * 启用后，业务登录（{@code completeLogin}）会按“PSK + 登录凭证”派生一条会话专用密钥
         * （见 {@link KcpSessionKeys}），客户端用同一套派生算法得到同一把钥匙。
         * <b>仍然需要 {@code key}</b>：PSK 是派生的根，没有它两端算不出同一把钥匙。
         * <p>
         * 它解决的是“一把 PSK 用所有会话”的复用面：GCM 的 nonce 唯一性只需在单条会话内成立，
         * 而且一条会话的密钥泄漏不会影响其它会话。PSK 仍然保留为<b>兜底</b>（老客户端/未登录前的
         * 认领前通道），所以开启它是向后兼容的。
         */
        private Boolean perSessionKeys;

        public String getKey() {
            return key;
        }

        public void setKey(String key) {
            this.key = key;
        }

        public Integer getKeyId() {
            return keyId;
        }

        public void setKeyId(Integer keyId) {
            this.keyId = keyId;
        }

        public Boolean getPerSessionKeys() {
            return perSessionKeys;
        }

        public void setPerSessionKeys(Boolean perSessionKeys) {
            this.perSessionKeys = perSessionKeys;
        }

        @Override
        public String toString() {
            // 密钥不落日志、不进异常消息。
            return "AeadConfig{key=****, keyId=" + keyId + ", perSessionKeys=" + perSessionKeys + "}";
        }
    }
}
