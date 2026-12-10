package com.zyd.game.engine.transport.kcp;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.SessionCloseReason;
import com.zyd.game.engine.transport.NettyDatagramTransportEngine;
import com.zyd.game.engine.transport.TransportEndpoint;
import com.zyd.game.engine.transport.tls.TlsContextFactory;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;

/**
 * <b>KCP</b> 传输引擎：一个端点一条 {@code DatagramChannel}，每个 (对端地址, conv) 一条 KCP 连接。
 *
 * <h2>它解决什么</h2>
 * 裸 UDP（{@code UdpNettyEngine}）是“最新优先、丢了就丢了”，适合<b>状态同步</b>；
 * KCP 在它之上加<b>可靠有序</b>（确认 + 重传 + 滑动窗口），适合<b>帧同步</b>
 * （用户 2026-10-17 拍板：状态同步不要求一致性，帧同步要求一致性）。
 * <p>
 * 两条通道<b>同时存在</b>：同一条玩家连接可以既有 TCP/WS 的可靠通道，又有
 * 裸 UDP（状态）与 KCP（帧）两条实时通道 —— 它们各自是独立的端点与会话。
 *
 * <h2>与裸 UDP 的三点差别（都是“改错了不报错”的类型）</h2>
 * <ol>
 *   <li><b>会话键是 (源地址, conv)</b>，不是源地址：客户端重连会换 conv，旧连接在超时窗口里
 *       不能吞掉新连接的数据报；</li>
 *   <li><b>接收缓冲按 {@code kcp.mtu} 设</b>：一个 KCP 分段不会超过 MTU，超过就会被内核截断
 *       （Netty 不报错），表现为“偶发重传/收不到”；</li>
 *   <li><b>有一个定时器</b>：每 {@code kcp.interval} 毫秒推进所有连接的时钟（重传/ACK/窗口探测
 *       都靠它）。定时器跑在<b>这条 Channel 的 EventLoop</b> 上，与入站同一线程 —— 所以 KCP
 *       状态不需要锁。</li>
 * </ol>
 *
 * <h2>加密</h2>
 * 本端点<b>明文</b>。{@code tls} 块配在 KCP 端点上会在启动期失败（TLS 只在 TCP/WS 上生效；
 * KCP 端点的加密请用 {@code kcp.aead}（AES-256-GCM，默认关闭、配了就必须生效））。这与全仓「绝不静默退回明文」的红线一致。
 *
 * <h2>认领</h2>
 * 与裸 UDP 共用 {@code UdpClaimRegistry} 与 {@code UdpClaimProtocol}：凭证由可靠通道的业务登录
 * 签发，客户端把 22 字节认领帧作为<b>第一条 KCP 消息</b>发出。未认领的会话只放行认领帧。
 *
 * <h2>构造签名与端口</h2>
 * 与另外三条传输一致：{@code public (GameServerEngine, TransportEndpoint)}，由
 * {@code TransportManager} 按 {@code transport.yaml} 的 {@code transportEngines} 反射创建。
 * 参数（MTU/窗口/刷新间隔）来自端点的 {@code kcp} 块，在<b>构造期</b>校验 —— 那时一个端口都还没绑。
 *
 * @see KcpSessionManager
 * @see KcpInboundHandler
 * @see KcpParameters
 */
public class KcpNettyEngine extends NettyDatagramTransportEngine {

    /**
     * KCP 定时器模式的系统属性键。
     * <p>
     * 与 {@code com.zyd.game.engine.config.SystemPropertyKeys#KCP_TIMER_MODE} 同值。
     * 这里保留一份字面量是为了<b>不引入 kcp → config 的 import 边</b>（那条边与
     * {@code config → kcp} 构成包级双向依赖，会被 {@code PackageStructureTest} 拦下）。
     * 改键名时两处必须一起改；判据是 {@code KcpNettyEngine} 的 A/B 开关仍能生效。
     */
    private static final String KCP_TIMER_MODE = "com.zyd.game.engine.kcp.timerMode";

    /**
     * 安全网扫描周期（毫秒）：只做"死链检测 + 给有待办的会话补挂任务"，<b>不推进</b> KCP。
     * <p>
     * 取 1 秒而不是 {@code kcp.interval}：推进已经由 {@link KcpTicker} 按会话按需完成；
     * 安全网只是兜底（对端彻底静默时的死链发现、以及"漏挂"的自愈）。
     * 1 秒一次遍历 vs 原来 10ms 一次，空闲场景的唤醒次数约降到 1/100。
     */
    private static final long SAFETY_SCAN_PERIOD_MS = 1000L;

    private final KcpSessionManager kcpSessionManager;

    /** 本端点的 KCP 参·数（构造期解析并校验一次）。 */
    private final KcpParameters parameters;

    /**
     * 定时器句柄；{@code null} = 还没启动或已回滚。
     * <p>
     * <b>为什么必须显式取消</b>：EventLoop 组是进程内<b>共享</b>的，关引擎不会关组 ——
     * 不取消的话，每次“启动 → 关闭”都会在共享 EventLoop 上留下一个永不结束的定时任务，
     * 反复重启会持续累积（而且它还会遍历已经清空的会话表）。
     */
    private volatile ScheduledFuture<?> ticker;

    public KcpNettyEngine(GameServerEngine server, TransportEndpoint endpoint) {
        this(server, endpoint, KcpParameters.from(endpoint.kcp(), endpoint.label()));
    }

    private KcpNettyEngine(GameServerEngine server, TransportEndpoint endpoint, KcpParameters parameters) {
        // TLS 一律不声明 ALPN：KCP 是明文，ALPN 是 TLS 层的东西（KCP 的加密是 AEAD，不是 TLS）。
        // 接收缓冲 = MTU + AEAD 固定开销：一个 KCP 分段不会超过 MTU，而加密后线上数据报会多出
        // 明文头与 GCM tag（见 KcpAead.OVERHEAD）。少算它 = 每个加密数据报都被内核截断，
        // 而 Netty 不报错 —— 现象是“所有包都解不开/永远收不齐”。
        super(server, new KcpSessionManager(server, parameters), "KcpNettyEngine", endpoint,
                TlsContextFactory.NO_ALPN,
                parameters.mtu() + (parameters.aead() == null ? 0 : parameters.aead().overhead()),
                resolveReusePort(endpoint),
                // KCP 不开 UDP_GRO：状态机按数据报边界推进，聚合路径在本仓库没有实测过
                // （理由见 KcpConfig#reusePort 的注释）。
                false);
        this.kcpSessionManager = (KcpSessionManager) this.sessionManager;
        this.parameters = parameters;
    }

    /**
     * 解析 {@code kcp.reusePort}：{@code null} / {@code false} = 不开；{@code true} = 开，
     * 且<b>必须是 epoll</b>（否则启动期失败）。
     */
    static boolean resolveReusePort(TransportEndpoint endpoint) {
        KcpConfig kcp = endpoint.kcp();
        boolean requested = kcp != null && Boolean.TRUE.equals(kcp.getReusePort());
        if (requested) {
            requireEpollFor(endpoint, "kcp.reusePort", "同一端口绑多条 DatagramChannel，把收包摊到多核");
        }
        return requested;
    }

    @Override
    public KcpSessionManager getSessionManager() {
        return kcpSessionManager;
    }

    /**
     * 本端点的“登录到认领之间的窗口”（毫秒），来自 {@code kcp.claimTimeoutMS}。
     * <p>
     * 给两处用：① 认领凭证的有效期（引擎级登记表取所有 UDP 家族端点的<b>最小值</b>）；
     * ② 未认领会话的回收超时（{@link KcpSessionManager} 覆写 {@code validateTimeoutMS()}）。
     */
    public int claimTimeoutMS() {
        return parameters.claimTimeoutMS();
    }

    /** 本端点的 KCP 参数（压测端/用例读它来建同参数的客户端）。 */
    public KcpParameters parameters() {
        return parameters;
    }

    /**
     * 注入每会话密钥登记表（由 {@code TransportManager} 在启动期调；{@code null} = 未启用）。
     * <p>
     * <b>必须是 public</b>：{@code TransportManager} 在父包 {@code transport} 里，
     * 而本类是 {@code transport.kcp} 的包内类型 —— 包内可见的方法它调不到。
     */
    public void setSessionKeyRegistry(KcpSessionKeyRegistry registry) {
        kcpSessionManager.setSessionKeyRegistry(registry);
    }

    @Override
    protected ChannelHandler createChannelInitializer() {
        return new KcpInboundHandler(server, kcpSessionManager);
    }

    /**
     * 绑定成功后启动"推进 KCP 时钟"的机制（P1-2，2026-12-07：从 10ms 全量扫描改为按需调度）。
     * <p>
     * <b>为什么在 EventLoop 上</b>：KCP 状态只在一条线程上安全（入站、发送、定时器）。
     * 用共享组里的别的线程会让"入站与定时器并发改状态"，而现象是偶发丢消息。
     * <p>
     * <b>两件东西</b>：
     * <ul>
     *   <li>{@link KcpTicker}：每条会话<b>按需</b>挂推进任务 —— 什么都没待办就不挂
     *       （空闲连接不再每 10ms 被扫一次）；有 todo 时按 {@code kcp.interval} 醒；
     *       入站/出站后立即补挂，保证 ACK 与重传的延迟不劣于改造前。</li>
     *   <li>一个<b>1 秒</b>的安全网：只做「死链检测 + 补挂任务」，<b>不推进</b> KCP。
     *       对端彻底静默时 {@code channelRead0} 不会再来，死链只能在这里发现；
     *       它同时是"某次补挂漏了"的自愈路径。</li>
     * </ul>
     * 唤醒次数：空闲场景从"每会话每 10ms"降到"每 1s 一次遍历"，约 1/100。
     */
    @Override
    protected void afterBind(Channel channel) {
        int interval = parameters.interval();
        if (fullScanMode()) {
            // 【对照组：改造前的行为】每 interval 对**所有**会话 tick 一次（含空闲的）。
            // 只在 -Dcom.zyd.game.engine.kcp.timerMode=full-scan 时走这里，用于 A/B 复现
            // （见 KCP_TIMER_MODE）。生产不要开。
            this.ticker = channel.eventLoop().scheduleAtFixedRate(() -> {
                int now = KcpClock.nowMs();
                for (KcpSessionImpl session : kcpSessionManager.sessions()) {
                    try {
                        if (session.isDead()) {
                            EngineLogger.defaultLog.warn("<KcpNettyEngine> KCP 连接已死链（重传次数达到上限），"
                                    + "关闭该会话；客户端需要重新建连：{}", session);
                            kcpSessionManager.closeSessionAsync(session, SessionCloseReason.KCP_DEAD_LINK, 0);
                            continue;
                        }
                        session.tick(now);
                    } catch (Throwable t) {
                        EngineLogger.defaultLog.error("<KcpNettyEngine> 全量扫描推进失败：{}", session, t);
                    }
                }
            }, interval, interval, TimeUnit.MILLISECONDS);
            EngineLogger.defaultLog.warn("<KcpNettyEngine> KCP 推进方式 = full-scan（每 {}ms 全量 tick，"
                    + "**基准对照组，生产不要开**）：这是改造前的行为，空闲连接也会被扫。", interval);
            return;
        }
        kcpSessionManager.setTicker(new KcpTicker(channel.eventLoop(), kcpSessionManager, interval));
        this.ticker = channel.eventLoop().scheduleAtFixedRate(() -> {
            for (KcpSessionImpl session : kcpSessionManager.sessions()) {
                try {
                    if (session.isDead()) {
                        // 死链：重传次数达到上限。这里必须关会话，否则它一直占着会话表与重传窗口，
                        // 直到空闲踢出（默认小时级）。
                        EngineLogger.defaultLog.warn("<KcpNettyEngine> KCP 连接已死链（重传次数达到上限），"
                                + "关闭该会话；客户端需要重新建连：{}", session);
                        kcpSessionManager.closeSessionAsync(session, SessionCloseReason.KCP_DEAD_LINK, 0);
                        continue;
                    }
                    session.ensureScheduled();
                } catch (Throwable t) {
                    // 单个连接的异常不能让整轮扫描停掉（那会让所有连接都不再重传）。
                    EngineLogger.defaultLog.error("<KcpNettyEngine> 安全网扫描失败：{}", session, t);
                }
            }
        }, SAFETY_SCAN_PERIOD_MS, SAFETY_SCAN_PERIOD_MS, TimeUnit.MILLISECONDS);
        EngineLogger.defaultLog.info("<KcpNettyEngine> KCP 按需推进已启用（刷新间隔 {}ms，安全网 {}ms，mtu={}，"
                        + "nodelay={}，fastResend={}，noCongestionControl={}，wnd={}/{}，claimTimeoutMS={}，"
                        + "加密={}）",
                interval, SAFETY_SCAN_PERIOD_MS, parameters.mtu(), parameters.nodelay(), parameters.fastResend(),
                parameters.noCongestionControl(), parameters.sndWnd(), parameters.rcvWnd(),
                parameters.claimTimeoutMS(),
                parameters.aead() == null ? "明文（kcp.aead 未配置）"
                        : "AEAD/AES-256-GCM（keyId=" + parameters.aead().keyId() + "，"
                                + (parameters.perSessionKeys()
                                        ? "每会话密钥：PSK 只作 HKDF 的根，业务数据报用登录时派生的那把"
                                        : "全局 PSK") + "）");
    }

    /**
     * 是否走"每 interval 全量 tick"的对照组（{@code -Dcom.zyd.game.engine.kcp.timerMode=full-scan}）。
     *
     * <p>
     * <b>非法值在启动期抛</b>而不是回落到默认：这个开关唯一用途是 A/B 对照，
     * 静默回落到 {@code scheduled} 会让"两轮数字一样"变成无法解释的现象。
     *
     * @throws IllegalArgumentException 取值既不是 {@code scheduled} 也不是 {@code full-scan}
     */
    static boolean fullScanMode() {
        String raw = System.getProperty(KCP_TIMER_MODE);
        if (raw == null) {
            return false;
        }
        String value = raw.trim();
        if (value.isEmpty() || "scheduled".equalsIgnoreCase(value)) {
            return false;
        }
        if ("full-scan".equalsIgnoreCase(value)) {
            return true;
        }
        throw new IllegalArgumentException("<KcpNettyEngine> 系统属性 " + KCP_TIMER_MODE
                + "=" + raw + " 非法：只接受 scheduled（默认，按需调度）或 full-scan（基准对照组，改造前的行为）。"
                + "不要留空以外的占位值 —— 本开关只用于 A/B 对比，拼错会让两轮跑成同一条路径。");
    }

    /** 回滚时先取消定时器，再走父类的“关 Channel → 回滚会话 → 归还共享组”。 */
    @Override
    protected void _rollbackOnce() {
        ScheduledFuture<?> currentTicker = this.ticker;
        this.ticker = null;
        if (currentTicker != null) {
            currentTicker.cancel(false);
        }
        super._rollbackOnce();
    }
}
