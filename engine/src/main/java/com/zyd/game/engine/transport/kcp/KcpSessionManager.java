package com.zyd.game.engine.transport.kcp;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.event.Subscribe;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.SessionCloseEvent;
import com.zyd.game.engine.api.session.SessionCloseReason;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.session.SessionImpl;
import com.zyd.game.engine.session.SessionManager;

import io.netty.channel.socket.DatagramChannel;

/**
 * KCP 会话管理器：在 {@link SessionManager} 之上多一张<b>(对端地址, conv) → 会话</b>的表。
 *
 * <h2>为什么键里要有 conv</h2>
 * 一个 DatagramChannel 服务全部对端，所以入站必须先由“源地址”找连接；而 KCP 的连接标识是
 * conv（客户端重连时会换一个新的）。只用地址当键会让“新连接的数据报喂进旧连接的状态机”，
 * 现象是“重连后第一条消息丢失”。只用 conv 当键则会让不同对端撞同一个 conv 时串线。
 *
 * <h2>会话是“凭空出现”的，所以复用连接数限制</h2>
 * 第一个来自某个 (地址, conv) 的合法数据报就<b>建立</b>会话，走
 * {@link SessionManager#checkSession}（总连接数 / IP 白名单 / 黑名单 / 每 IP 上限）。
 * 被拒绝时返回 {@code null}，调用方丢弃这个数据报 —— KCP 没有“拒绝连接”可以回给对端。
 *
 * <h2>不变量与谁保证</h2>
 * <ul>
 *   <li><b>同一个 (地址, conv) 只对应一个可用会话</b>：{@code putIfAbsent} +
 *       {@code replace(key, expected, new)}（与 UDP 同一处置，见 {@code openSession}）。</li>
 *   <li><b>会话关闭时这张表一定被清理</b>：唯一出口 {@link #onSessionClosed}，由
 *       {@code SessionManager.closeSession()} 调用（空闲踢人 / 关服 / 读异常 / 死链四条路径
 *       最终都汇到那里）。不清理就是内存泄漏，而且“同一客户端重连后被判成新会话”。</li>
 *   <li><b>KCP 状态只在 EventLoop 上碰</b>：入站与定时器都在那条 Channel 的 EventLoop 上；
 *       这张表本身是并发的（会话关闭跑在别的线程），所以用条件操作。</li>
 * </ul>
 *
 * <h2>与可靠通道的绑定（与裸 UDP 的 D5 同一语义）</h2>
 * 认领成功时记下归属（会话上的字段）与反向索引（可靠会话 id → 本端点的 KCP 会话）。
 * 两层缺一不可：<b>事件</b>让资源早点释放；<b>使用前校验</b>（{@code KcpInboundHandler}）
 * 保证不变量 —— 事件走 {@code submitDroppable}，关服时允许丢弃，只靠事件会 fail-open。
 *
 * @see KcpSessionImpl
 * @see KcpInboundHandler
 */
public class KcpSessionManager extends SessionManager {

    private final GameServerEngine server;
    private final KcpParameters parameters;

    /** (对端地址, conv) → 会话。 */
    private final ConcurrentHashMap<KcpKey, KcpSessionImpl> sessionByKey =
            new ConcurrentHashMap<KcpKey, KcpSessionImpl>();

    /** 归属可靠会话 id → 本端点的 KCP 会话（认领成功时建、会话关闭时摘）。 */
    private final ConcurrentHashMap<Integer, KcpSessionImpl> sessionByReliableSessionKey =
            new ConcurrentHashMap<Integer, KcpSessionImpl>();

    private final AtomicLong droppedUnclaimedMessages = new AtomicLong();
    private final AtomicLong droppedOrphanedMessages = new AtomicLong();
    private final AtomicLong droppedMalformedMessages = new AtomicLong();
    private final AtomicLong droppedUndecryptableDatagrams = new AtomicLong();

    /**
     * 按需推进器（P1-2，2026-12-07）：只在端点绑定成功后注入一次，之后只读。
     * <p>
     * <b>为什么放在管理器上</b>：会话是它建的（{@link #openSession}），
     * 注入点只有一处；而推进器需要 EventLoop（只有引擎知道）。两者在这里交汇。
     */
    private volatile KcpTicker ticker;

    void setTicker(KcpTicker ticker) {
        this.ticker = ticker;
    }

    KcpSessionManager(GameServerEngine server, KcpParameters parameters) {
        super(server);
        this.server = server;
        this.parameters = parameters;
    }

    /** 服务启动时订阅“会话关闭”事件（幂等性由“本命令只能执行一次”保证）。 */
    @Override
    protected void _executeOnce() throws Throwable {
        super._executeOnce();
        server.getEventBusProvider().getSessionCommonEventBus().registerByReflection(this);
    }

    /** 本端点的 KCP 参数（引擎构造期解析一次，之后只读）。 */
    KcpParameters parameters() {
        return parameters;
    }

    /** 本端点的认领窗口（毫秒）；{@link KcpNettyEngine#claimTimeoutMS()} 从它取值。 */
    int claimTimeoutMS() {
        return parameters.claimTimeoutMS();
    }

    /** 本端点的 AEAD 加密层；{@code null} = 明文（默认）。 */
    KcpAead aead() {
        return parameters.aead();
    }

    /**
     * 每会话密钥登记表（引擎级）；{@code null} = 本引擎没有启用 {@code perSessionKeys} 的端点。
     * <p>
     * 由 {@code TransportManager} 在启动期注入（它才知道有哪些端点、哪些启用了每会话密钥）。
     */
    private volatile KcpSessionKeyRegistry sessionKeyRegistry;

    void setSessionKeyRegistry(KcpSessionKeyRegistry registry) {
        this.sessionKeyRegistry = registry;
    }

    /** 本端点是否要求加密（PSK 或每会话密钥）。 */
    boolean isAeadEnabled() {
        return parameters.aead() != null || parameters.perSessionKeys();
    }

    /**
     * 按 keyId 取所有候选密钥：PSK（若 keyId 匹配）在前，每会话密钥在后。
     * <p>
     * <b>为什么返回列表</b>：keyId 是派生的 31 位值，会话多时可能冲突；入站路径逐个尝试解密，
     * AEAD 解错钥匙会认证失败，代价只是一次解密尝试。**不能**“按 keyId 覆盖登记”，
     * 那会让先来的会话永远解不开。
     */
    List<KcpAead> resolveAeads(int keyId) {
        List<KcpAead> keys = new ArrayList<KcpAead>(2);
        KcpAead psk = parameters.aead();
        if (psk != null && psk.keyId() == keyId) {
            keys.add(psk);
        }
        KcpSessionKeyRegistry registry = this.sessionKeyRegistry;
        if (registry != null) {
            keys.addAll(registry.resolveAll(keyId));
        }
        return keys;
    }

    /**
     * 本端点的“未认领会话”回收超时 = {@code kcp.claimTimeoutMS}。
     * <p>
     * 与 UDP 同一理由：不复用 {@code session.validateTimeoutMS}（那个键在基准配置里是 1 小时，
     * 会让未认领的 KCP 会话占一小时）。
     */
    @Override
    protected long validateTimeoutMS() {
        return parameters.claimTimeoutMS();
    }

    /** 可靠通道会话关闭 → 关掉绑定到它的 KCP 会话（D5 的“加速”那一层）。 */
    @Subscribe
    public void onReliableSessionClosed(SessionCloseEvent event) {
        int reliableSessionIdKey = event.session.getSessionIdKey();
        // 每会话密钥与认领凭证绑在同一条可靠会话上：会话关了就把密钥摘掉（幂等）。
        // 即使这条可靠会话在本端点没有绑定的 KCP 会话，密钥也必须摘 —— 否则表会只增不减。
        KcpSessionKeyRegistry keyRegistry = this.sessionKeyRegistry;
        if (keyRegistry != null) {
            keyRegistry.removeByReliableSession(reliableSessionIdKey);
        }
        KcpSessionImpl bound = sessionByReliableSessionKey.remove(reliableSessionIdKey);
        if (!isUsable(bound)) {
            return;
        }
        EngineLogger.defaultLog.info("<KcpSessionManager> 可靠会话 sessionId={} 已关闭，连带关闭绑定它的 "
                        + "KCP 会话（sessionId={}，对端={}，conv={}）：KCP 没有自己的登录，可靠通道是它的身份来源",
                reliableSessionIdKey, bound.getSessionIdKey(), bound.getRemoteAddress(),
                Integer.toUnsignedString(bound.conv()));
        closeSessionAsync(bound, SessionCloseReason.RELIABLE_SESSION_CLOSED, 0);
    }

    /**
     * 认领成功时记录绑定（会话上的归属 + 反向索引）。
     * <p>
     * <b>先摘旧键</b>：同一条 KCP 会话可以再次认领（客户端重登拿新票）。不摘旧键的话，
     * 旧可靠会话关闭时会把这条会话误关 —— 而它此刻属于新会话，正该继续用。
     */
    void bindToReliableSession(KcpSessionImpl session, SessionIdentifier reliableSession) {
        int previousKey = session.getClaimedReliableSessionIdKey();
        session.setClaimedReliableSession(reliableSession);
        if (previousKey != -1) {
            sessionByReliableSessionKey.remove(previousKey, session);
        }
        sessionByReliableSessionKey.put(reliableSession.getSessionIdKey(), session);
    }

    /** 被丢弃的“未认领消息”数（累计）；排查“客户端一直超时”时先看它。 */
    public long droppedUnclaimedMessages() {
        return droppedUnclaimedMessages.get();
    }

    void recordDroppedUnclaimedMessage() {
        droppedUnclaimedMessages.incrementAndGet();
    }

    /** 被丢弃的“归属可靠会话已不在”的消息数（累计）；排查“玩家掉线后 KCP 还在发”时先看它。 */
    public long droppedOrphanedMessages() {
        return droppedOrphanedMessages.get();
    }

    void recordDroppedOrphanedMessage() {
        droppedOrphanedMessages.incrementAndGet();
    }

    /** 被丢弃的“无法成帧 / 数据报非法”的消息数（累计）。 */
    public long droppedMalformedMessages() {
        return droppedMalformedMessages.get();
    }

    void recordDroppedMalformedMessage() {
        droppedMalformedMessages.incrementAndGet();
    }

    /**
     * 被丢弃的“<b>解不开</b>”的数据报数（累计）。
     * <p>
     * <b>为什么要与 {@code droppedMalformedMessages} 分开</b>：两者的处置完全不同 ——
     * 后者是“客户端组包/KCP 版本问题”（要改客户端），前者几乎只有三种原因：
     * ① 客户端与引擎的密钥/keyId 不一致；② 明文客户端连了加密端点；③ 有人在乱发。
     * 合成一个数会让“加密配错了”表现成“网络坏了”。
     */
    public long droppedUndecryptableDatagrams() {
        return droppedUndecryptableDatagrams.get();
    }

    void recordDroppedUndecryptableDatagram() {
        droppedUndecryptableDatagrams.incrementAndGet();
    }

    /** 该 (对端, conv) <b>还能用</b>的会话；没有（或正在关闭）时返回 {@code null}。 */
    public KcpSessionImpl sessionFor(InetSocketAddress peer, int conv) {
        KcpSessionImpl session = sessionByKey.get(new KcpKey(peer, conv));
        return isUsable(session) ? session : null;
    }

    /** 当前全部可用会话的快照视图（定时器遍历用；弱一致，遍历期间的增删不影响正确性）。 */
    Collection<KcpSessionImpl> sessions() {
        return sessionByKey.values();
    }

    /**
     * 取（或建立）某个 (对端, conv) 的会话。
     * <p>
     * 与 {@code UdpSessionManager.openSession} 同一处置：老会话可能“已关闭但还没摘表”
     * （摘表是异步的），所以分三种情况（没人占 / 占位者可用 / 占位者不可用 → 条件替换），
     * 不能只写 {@code putIfAbsent}。
     *
     * @return 会话；被连接数 / IP 名单拒绝时返回 {@code null}（调用方丢弃这个数据报）
     */
    KcpSessionImpl openSession(DatagramChannel channel, InetSocketAddress peer, int conv) {
        // 两阶段构造：会话先建（它持有 AEAD 密钥与出站 nonce 状态），再建 KCP 连接并把
        // “输出数据报”这件事交回会话 —— 加密必须在会话上做，因为它才知道用哪把钥匙。
        KcpSessionImpl session = new KcpSessionImpl(channel, peer, this);
        KcpConnection connection = new KcpConnection(conv,
                (data, offset, length, c) -> session.sendDatagram(data, offset, length));
        parameters.applyTo(connection);
        session.setConnection(connection);
        KcpTicker currentTicker = this.ticker;
        if (currentTicker != null) {
            session.setTicker(currentTicker);
            // 新会话还没有待办，ensureScheduled 是空操作；这里调用只是为了把
            // "会话建立即纳入调度"写成显式的一步（将来新增初始待发内容时不会漏）。
            session.ensureScheduled();
        }

        KcpKey key = new KcpKey(peer, conv);
        while (true) {
            KcpSessionImpl elder = sessionByKey.putIfAbsent(key, session);
            if (elder == null) {
                break;
            }
            if (isUsable(elder)) {
                return elder;
            }
            if (sessionByKey.replace(key, elder, session)) {
                break;
            }
        }
        if (!checkSession(session)) {
            sessionByKey.remove(key, session);
            return null;
        }
        addSessionImpl(session);
        return session;
    }

    /** 会话关闭的唯一出口：把键与归属反向索引摘掉（条件删除，避免误删重连后的新会话）。 */
    @Override
    protected void onSessionClosed(SessionImpl sessionImpl) {
        if (sessionImpl instanceof KcpSessionImpl) {
            KcpSessionImpl session = (KcpSessionImpl) sessionImpl;
            sessionByKey.remove(new KcpKey(session.getRemoteAddress(), session.conv()), session);
            int reliableSessionIdKey = session.getClaimedReliableSessionIdKey();
            if (reliableSessionIdKey != -1) {
                sessionByReliableSessionKey.remove(reliableSessionIdKey, session);
            }
        }
    }

    private static boolean isUsable(KcpSessionImpl session) {
        return session != null && !session.isClosed() && !session.isWillClose();
    }

    /** 会话键：对端地址 + conv（值语义，可安全用作 ConcurrentHashMap 的键）。 */
    private static final class KcpKey {

        private final InetSocketAddress peer;
        private final int conv;

        KcpKey(InetSocketAddress peer, int conv) {
            this.peer = peer;
            this.conv = conv;
        }

        @Override
        public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            if (!(other instanceof KcpKey)) {
                return false;
            }
            KcpKey that = (KcpKey) other;
            return conv == that.conv && peer.equals(that.peer);
        }

        @Override
        public int hashCode() {
            return 31 * peer.hashCode() + conv;
        }

        @Override
        public String toString() {
            return peer + "/conv=" + Integer.toUnsignedString(conv);
        }
    }
}
