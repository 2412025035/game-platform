package com.zyd.game.engine.transport.kcp;

/**
 * KCP 端点参数的<b>已校验值</b>（不可变）：由 {@link KcpConfig} 解析而来，同时供引擎与压测端使用。
 *
 * <h2>为什么要有这一层（而不是直接用 {@link KcpConfig}）</h2>
 * {@code KcpConfig} 的字段全是 {@code Integer}（YAML 里“没写”与“写了 0”必须能区分），
 * 而运行期需要的是“确定的值”。把解析与校验集中到 {@link #from(KcpConfig, String)} 一处，
 * 才能保证<b>启动期</b>就拒绝非法取值 —— 而不是让 KCP 内部“静默夹到合法区间”。
 * <p>
 * <b>判据</b>：会静默改变行为的配置必须在启动期失败（与 {@code udp.maxDatagramBytes} /
 * {@code udp.claimTimeoutMS} 同一条判据）。例如 {@code rcvWnd=8} 会被 KCP 悄悄抬到 128，
 * 配置的人以为“窗口调小了”，实际没有。
 *
 * <h2>默认值（“追延迟”档）</h2>
 * <ul>
 *   <li>{@code mtu=1400}：以太网 MTU 1500 减去 IP/UDP 头，避免分片；</li>
 *   <li>{@code nodelay=1, interval=10, fastResend=2, noCongestionControl=1}：
 *       KCP 文档里的“最快”配置方向（比默认的 100ms 刷新、无快速重传更适合帧同步）；</li>
 *   <li>{@code sndWnd=128, rcvWnd=128}：一帧通常远小于一个分段，128 足够覆盖突发；</li>
 *   <li>{@code claimTimeoutMS=5000}：与 {@code udp.claimTimeoutMS} 的默认值一致。</li>
 * </ul>
 *
 * <h2>并发约定</h2>
 * 全字段 {@code final}，构造后只读；可被任意线程读取。
 */
public final class KcpParameters {

    /** 默认 MTU（字节）。 */
    public static final int DEFAULT_MTU = 1400;
    /** 默认 nodelay（1 = 无延迟）。 */
    public static final int DEFAULT_NODELAY = 1;
    /** 默认内部刷新间隔（毫秒）。 */
    public static final int DEFAULT_INTERVAL = 10;
    /** 默认快速重传阈值。 */
    public static final int DEFAULT_FAST_RESEND = 2;
    /** 默认关闭拥塞控制（帧同步场景）。 */
    public static final boolean DEFAULT_NO_CONGESTION_CONTROL = true;
    /** 默认发送窗口（分段数）。 */
    public static final int DEFAULT_SND_WND = 128;
    /** 默认接收窗口（分段数）。 */
    public static final int DEFAULT_RCV_WND = 128;
    /** 默认认领窗口（毫秒）。 */
    public static final int DEFAULT_CLAIM_TIMEOUT_MS = 5000;

    /**
     * MTU 上限。
     * <p>
     * 与 {@code Kcp.MTU_MAX} 一致：超过 1500 会依赖链路不分片，而且拥塞控制里的
     * {@code mss * mss} 是 32 位运算，取值过大会溢出。两处常量必须一起改。
     */
    public static final int MAX_MTU = 1500;

    /** 接收窗口下限（KCP 的硬约束：一条消息最多 128 个分段）。 */
    public static final int MIN_RCV_WND = 128;

    private final int mtu;
    private final int nodelay;
    private final int interval;
    private final int fastResend;
    private final boolean noCongestionControl;
    private final int sndWnd;
    private final int rcvWnd;
    private final int claimTimeoutMS;
    private final KcpAead aead;
    private final boolean perSessionKeys;

    private KcpParameters(int mtu, int nodelay, int interval, int fastResend,
            boolean noCongestionControl, int sndWnd, int rcvWnd, int claimTimeoutMS, KcpAead aead,
            boolean perSessionKeys) {
        this.mtu = mtu;
        this.nodelay = nodelay;
        this.interval = interval;
        this.fastResend = fastResend;
        this.noCongestionControl = noCongestionControl;
        this.sndWnd = sndWnd;
        this.rcvWnd = rcvWnd;
        this.claimTimeoutMS = claimTimeoutMS;
        this.aead = aead;
        this.perSessionKeys = perSessionKeys;
    }

    /**
     * 解析并校验一个端点的 {@code kcp} 块。
     *
     * @param config 配置；{@code null} = 没写这一段 → 全部用默认值
     * @param label  端点标识（{@code transportEngines[i]}），只出现在错误消息里
     * @return 已校验的参数（非 {@code null}）
     * @throws IllegalStateException 任一项越界：消息里点名端点与键，并给出允许范围
     */
    public static KcpParameters from(KcpConfig config, String label) {
        if (config == null) {
            return new KcpParameters(DEFAULT_MTU, DEFAULT_NODELAY, DEFAULT_INTERVAL,
                    DEFAULT_FAST_RESEND, DEFAULT_NO_CONGESTION_CONTROL, DEFAULT_SND_WND,
                    DEFAULT_RCV_WND, DEFAULT_CLAIM_TIMEOUT_MS, null, false);
        }
        int mtu = value(config.getMtu(), DEFAULT_MTU);
        if (mtu < 50 || mtu > MAX_MTU) {
            throw fail(label, "kcp.mtu", mtu, "[50, " + MAX_MTU + "]",
                    "一个 KCP 分段就是一个数据报，超过 " + MAX_MTU + " 会依赖链路不分片；"
                            + "而且拥塞控制里的 mss*mss 是 32 位运算，取值过大会溢出。");
        }
        // AEAD 默认关闭；配了就必须生效（缺 key / 格式错 / 长度错都在这里启动期失败）。
        boolean perSessionKeys = config.getAead() != null
                && Boolean.TRUE.equals(config.getAead().getPerSessionKeys());
        if (perSessionKeys && (config.getAead().getKey() == null || config.getAead().getKey().trim().isEmpty())) {
            throw new IllegalStateException("<KcpNettyEngine> " + label + " 配了 kcp.aead.perSessionKeys，"
                    + "但没写 kcp.aead.key：每会话密钥是由「PSK + 登录凭证」派生的（见 KcpSessionKeys），"
                    + "没有 PSK 两端算不出同一把钥匙。请补上 key，或关掉 perSessionKeys。");
        }
        KcpAead aead = config.getAead() == null ? null
                : KcpAead.fromHex(config.getAead().getKey(), config.getAead().getKeyId(), label);
        if (aead != null && mtu + aead.overhead() > MAX_MTU) {
            throw fail(label, "kcp.mtu", mtu, "<= " + (MAX_MTU - aead.overhead()) + "（启用 kcp.aead 时）",
                    "AEAD 给每个数据报加 " + aead.overhead() + " 字节（明文头 + GCM tag），"
                            + "线上数据报 = mtu + " + aead.overhead() + "，超过 " + MAX_MTU
                            + " 会依赖链路不分片。请把 mtu 调到 " + (MAX_MTU - aead.overhead()) + " 以内。");
        }
        int nodelay = value(config.getNodelay(), DEFAULT_NODELAY);
        if (nodelay < 0 || nodelay > 2) {
            throw fail(label, "kcp.nodelay", nodelay, "[0, 2]",
                    "0=普通（RTO 下限 100ms）、1=无延迟（30ms）、2=更激进的重传步长。");
        }
        int interval = value(config.getInterval(), DEFAULT_INTERVAL);
        if (interval < 10 || interval > 5000) {
            throw fail(label, "kcp.interval", interval, "[10, 5000]",
                    "KCP 内部会把它静默夹到该区间 —— 静默改变行为正是这条校验要挡住的东西。");
        }
        int fastResend = value(config.getFastResend(), DEFAULT_FAST_RESEND);
        if (fastResend < 0) {
            throw fail(label, "kcp.fastResend", fastResend, ">= 0（0 = 关闭）", "负值没有语义。");
        }
        int nc = value(config.getNoCongestionControl(), DEFAULT_NO_CONGESTION_CONTROL ? 1 : 0);
        if (nc != 0 && nc != 1) {
            throw fail(label, "kcp.noCongestionControl", nc, "0 或 1", "它只接受两个取值。");
        }
        int sndWnd = value(config.getSndWnd(), DEFAULT_SND_WND);
        if (sndWnd < 1 || sndWnd > 65535) {
            throw fail(label, "kcp.sndWnd", sndWnd, "[1, 65535]", "窗口是分段数。");
        }
        int rcvWnd = value(config.getRcvWnd(), DEFAULT_RCV_WND);
        if (rcvWnd < MIN_RCV_WND || rcvWnd > 65535) {
            throw fail(label, "kcp.rcvWnd", rcvWnd, "[" + MIN_RCV_WND + ", 65535]",
                    "KCP 会把接收窗口静默抬到 " + MIN_RCV_WND + "（一条消息最多 "
                            + MIN_RCV_WND + " 个分段），配得更小等于没配。");
        }
        int claimTimeoutMS = value(config.getClaimTimeoutMS(), DEFAULT_CLAIM_TIMEOUT_MS);
        if (claimTimeoutMS <= 0) {
            throw fail(label, "kcp.claimTimeoutMS", claimTimeoutMS, "> 0",
                    "它同时是凭证有效期与未认领会话的回收超时；静默按默认值跑会让这条安全参数"
                            + "看起来生效了、实际宽了 " + DEFAULT_CLAIM_TIMEOUT_MS + "ms。");
        }
        return new KcpParameters(mtu, nodelay, interval, fastResend, nc == 1, sndWnd, rcvWnd,
                claimTimeoutMS, aead, perSessionKeys);
    }

    private static int value(Integer configured, int defaultValue) {
        return configured == null ? defaultValue : configured;
    }

    private static IllegalStateException fail(String label, String key, int actual, String expected,
            String why) {
        return new IllegalStateException("<KcpNettyEngine> " + label + " 的 " + key + "=" + actual
                + " 非法（允许 " + expected + "）：" + why + " 请改成合法值或删掉这一项。");
    }

    /** 把参数应用到一条连接（引擎建会话时、压测端建客户端时都走这里，保证两端一致）。 */
    public void applyTo(KcpConnection connection) {
        connection.configure(this);
    }

    public int mtu() {
        return mtu;
    }

    public int nodelay() {
        return nodelay;
    }

    public int interval() {
        return interval;
    }

    public int fastResend() {
        return fastResend;
    }

    public boolean noCongestionControl() {
        return noCongestionControl;
    }

    public int sndWnd() {
        return sndWnd;
    }

    public int rcvWnd() {
        return rcvWnd;
    }

    public int claimTimeoutMS() {
        return claimTimeoutMS;
    }

    /** AEAD 加密层；{@code null} = 明文（默认）。 */
    public KcpAead aead() {
        return aead;
    }

    /** 是否启用每会话密钥（由 {@code kcp.aead.perSessionKeys} 开启）。 */
    public boolean perSessionKeys() {
        return perSessionKeys;
    }

    /** 每个数据报的 AEAD 固定开销（字节）；明文时为 0。 */
    public int aeadOverhead() {
        return aead == null ? 0 : aead.overhead();
    }

    @Override
    public String toString() {
        return "KcpParameters{mtu=" + mtu + ", nodelay=" + nodelay + ", interval=" + interval
                + ", fastResend=" + fastResend + ", noCongestionControl=" + noCongestionControl
                + ", sndWnd=" + sndWnd + ", rcvWnd=" + rcvWnd
                + ", claimTimeoutMS=" + claimTimeoutMS
                + ", aead=" + (aead == null ? "(明文)" : aead)
                + ", perSessionKeys=" + perSessionKeys + "}";
    }
}
