package com.zyd.game.engine.transport.udp;

import java.net.InetSocketAddress;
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
 * UDP 会话管理器：在 {@link SessionManager} 之上多一张<b>对端地址 → 会话</b>的表。
 *
 * <h2>为什么需要这张表</h2>
 * {@code SessionManager} 的 {@code registeredSessionMap} 是按 {@code sessionIdKey} 索引的，
 * 而 UDP 的入站数据报只带一个<b>源地址</b> —— 必须先把源地址翻成会话，才能走后面那套
 * "累积器 + 分帧 + 派发"（与 TCP 从 Channel 翻会话是同一件事，只是键不同）。
 *
 * <h2>会话是"凭空出现"的，所以复用连接数限制</h2>
 * 第一个来自某个对端地址的数据报就<b>建立</b>一个会话，走
 * {@link SessionManager#checkSession} 那套检查（总连接数 / IP 白名单 / IP 黑名单 /
 * 每 IP 连接数上限）。也就是说 UDP 的"连接数"= <b>当前有会话的对端地址数</b>，
 * 这与 TCP 的语义一致，配置不用改。被拒绝时返回 {@code null}，
 * 调用方把这个数据报丢掉 —— UDP 没有"拒绝连接"可以回给对端。
 *
 * <h2>不变量与谁保证</h2>
 * <ul>
 *   <li><b>同一个对端地址只对应一个可用的会话</b>：{@code sessionByPeer} 用
 *       {@code putIfAbsent} + {@code replace(key, expected, new)} 保证（不是 {@code put}）——
 *       见 {@link #openSession} 的注释（含"为什么 {@code willClose} 也算不可用"这个实测坑）。</li>
 *   <li><b>会话关闭时这张表一定被清理</b>：走 {@link #onSessionClosed} 这个唯一出口，
 *       而它由 {@code SessionManager.closeSession()} 调用（空闲踢人 / 关服 / 读异常三条路径
 *       最终都汇到那里）。不清理就是<b>内存泄漏</b>，而且表现是"同一个玩家重连后被判成新会话"，
 *       查起来毫无线索。</li>
 *   <li><b>入站路径单线程</b>：Netty 把一条 Channel 固定绑在一个 EventLoop 上，
 *       所以同一个 DatagramChannel 的 {@code channelRead0} 永远不会并发。
 *       但 {@code onSessionClosed} 跑在别的线程（调度线程 / 关服线程），
 *       所以两边的写必须用 {@code putIfAbsent} / {@code remove(key, value)} 这类条件操作。</li>
 * </ul>
 *
 * <h2>已知边界（别高估）</h2>
 * 被拒绝的对端<b>每个数据报都会重新走一次 {@code checkSession}</b>，于是
 * {@code NewSessionHandler} 的那条 WARN 也会按数据报的频率重复。TCP 上同一个问题表现为
 * "每次重连一条"，频率低得多。<b>失效条件/处置</b>：若某天被刷屏，给"被拒绝的对端地址"
 * 加一个带 TTL 且有容量上限的缓存（不能只加 TTL：伪造源地址的洪泛会让表无限增长）。
 *
 * <h2>与可靠通道的绑定（D5，2026-10-16）</h2>
 * 认领成功时本管理器记下两件事：会话上的归属（{@code UdpSessionImpl.claimedReliableSession}）
 * 与一张<b>反向索引</b>（可靠会话 id → 本端点的 UDP 会话）。反向索引的存在理由只有一个：
 * 可靠会话关闭时能 <b>O(1)</b> 找到"跟着关哪条 UDP 会话"，而不是扫一遍会话表
 * （会话数是万级，而关闭事件在掉线风暴里是每会话一条）。
 * <p>
 * <b>两层缺一不可</b>（设计文档 D5）：
 * <ul>
 *   <li><b>事件（加速）</b>：{@link #onReliableSessionClosed} 订阅 {@code SessionCloseEvent}，
 *       立刻关掉绑定到它的 UDP 会话。缺了它，离线玩家的 UDP 会话会一直占着，
 *       直到空闲踢出或它下次发数据报；</li>
 *   <li><b>使用前校验（不变量兜底）</b>：在 {@code UdpInboundHandler} 里，每个已认领会话的
 *       业务数据报都要先查"归属还在不在"。缺了它会 <b>fail-open</b> —— 会话事件走
 *       {@code SessionRequestLane.submitNonCritical}，<b>关服时允许丢弃</b>，
 *       于是"玩家已离线、UDP 会话还能发业务消息"。</li>
 * </ul>
 * <b>反向索引的已知局限</b>：它按可靠会话 id 索引，所以"同一条可靠会话在同一端点上认领了
 * 多条 UDP 会话"时只保留最近绑定的那一条（覆盖）。这不是漏洞（不变量由使用前校验保证），
 * 只是"事件这条加速路径会漏掉其余几条"；真要复现得让同一玩家用两个源端口认领同一张票的两份。
 *
 * @see UdpSessionImpl
 * @see UdpInboundHandler
 */
public class UdpSessionManager extends SessionManager {

    private final GameServerEngine server;

    private final ConcurrentHashMap<InetSocketAddress, UdpSessionImpl> sessionByPeer =
            new ConcurrentHashMap<InetSocketAddress, UdpSessionImpl>();

    /**
     * 反向索引：<b>归属可靠会话 id → 本端点的 UDP 会话</b>（认领成功时建、会话关闭时摘）。
     * <p>
     * 与 {@link #sessionByPeer} 同一处置：入站线程写、会话处理线程删，所以只能用条件操作
     * （{@code put} 覆盖是刻意的，见类注释"反向索引的已知局限"；删除用 {@code remove(key, value)}）。
     */
    private final ConcurrentHashMap<Integer, UdpSessionImpl> sessionByReliableSessionKey =
            new ConcurrentHashMap<Integer, UdpSessionImpl>();

    /** 本端点的"登录到认领之间的窗口"（毫秒），解析自 {@code udp.claimTimeoutMS}。 */
    private final int claimTimeoutMS;

    /**
     * 被丢弃的"未认领会话"数据报数（累计）。
     * <p>
     * <b>为什么必须有这个计数</b>（设计文档 D3）：未认领会话的非认领数据报是<b>静默丢弃</b>的
     * （不回包 —— 回了就是给任意伪造源地址一个免费的回包触发器）。没有计数时，
     * "客户端一直超时"这件事<b>无法区分</b>是"没认领"还是"网络坏"，而那两条的处置完全相反。
     */
    private final AtomicLong droppedUnclaimedDatagrams = new AtomicLong();

    /**
     * 被丢弃的"<b>归属可靠会话已经不在</b>"的数据报数（累计）。
     * <p>
     * <b>为什么要与 {@link #droppedUnclaimedDatagrams} 分开</b>：两者的处置<b>相反</b> ——
     * 前者要客户端<b>补认领</b>（它还没认领过），后者要客户端<b>重新登录</b>（它认领过，
     * 但可靠通道已经断了）。合成一个数就只能看到"有东西被丢了"，而查不出该让客户端做什么。
     */
    private final AtomicLong droppedOrphanedDatagrams = new AtomicLong();

    /**
     * 被丢弃的"<b>无法成帧 / 处理失败</b>"的数据报数（累计）。
     * <p>
     * <b>为什么单独一个计数</b>（D8）：这类丢弃的处置与另外两个都不同 ——
     * 未认领要<b>补认领</b>、归属没了要<b>重新登录</b>，而"无法成帧"要么是<b>客户端组帧错误</b>
     * （要改客户端），要么是<b>伪造源地址</b>（要防护）。没有这个计数时，两种情形都表现为
     * "偶尔有包没被处理"，而前者需要发版、后者需要安全处置 —— 合成一个数就查不出该做哪件。
     */
    private final AtomicLong droppedMalformedDatagrams = new AtomicLong();

    protected UdpSessionManager(GameServerEngine server, int claimTimeoutMS) {
        super(server);
        this.server = server;
        this.claimTimeoutMS = claimTimeoutMS;
    }

    /**
     * 服务启动时订阅"会话关闭"事件（幂等性由"本命令只能执行一次"保证，见 {@code Command}）。
     * <p>
     * <b>为什么挂在启动而不是构造期</b>：订阅是"服务在跑"的产物（没有会话就不会有事件），
     * 而构造期订阅会把 {@code this} 提前交给事件总线（this-escape）—— 与
     * {@code ModuleActorEntry} 那条注释同一判据。
     * <p>
     * <b>为什么不需要退订</b>：总线是<b>每个引擎一个</b>（{@code EventBusProvider} 在
     * {@code GameServerEngine} 构造期创建），本管理器的实例也由该引擎创建 ——
     * 引擎变成垃圾时订阅关系一起消失。{@code EventBus} 也<b>没有</b>退订接口。
     */
    @Override
    protected void _executeOnce() throws Throwable {
        super._executeOnce();
        server.getEventBusProvider().getSessionCommonEventBus().registerByReflection(this);
    }

    /**
     * 可靠通道会话关闭 → 关掉绑定到它的 UDP 会话（D5 的"加速"那一层）。
     * <p>
     * <b>必须是 public</b>：订阅靠反射扫注解方法（{@code EventBus.registerByReflection} 走
     * {@code getClass().getMethods()}），非 public 方法扫不到 —— 现象是"事件从不触发"，
     * 而没有任何报错。
     * <p>
     * <b>为什么方法体这么短</b>：它只做"摘索引 + 关会话"。真正的判断（该不该关、关了之后
     * 还能不能用）不在事件路径上 —— 事件可能被丢（{@code submitNonCritical}），
     * 所以不变量由 {@code UdpInboundHandler} 的使用前校验保证，这里只是让资源早点释放。
     * <p>
     * <b>幂等</b>：会话可能已经被别的路径关掉（空闲踢出 / 使用前校验），所以这里用
     * {@link #isUsable} 先过滤 —— 不依赖 {@code closeSessionAsync} 内部"已经是 willClose 就早退"
     * 这条实现细节（那是另一层的保证；依赖它等于把"关两次无害"这件事拆到两处各管一半）。
     */
    @Subscribe
    public void onReliableSessionClosed(SessionCloseEvent event) {
        int reliableSessionIdKey = event.session.getSessionIdKey();
        UdpSessionImpl bound = sessionByReliableSessionKey.remove(reliableSessionIdKey);
        if (!isUsable(bound)) {
            return;
        }
        EngineLogger.defaultLog.info("<UdpSessionManager> 可靠会话 sessionId={} 已关闭，连带关闭绑定它的 "
                        + "UDP 会话（sessionId={}，对端={}）：UDP 没有自己的登录，可靠通道是它的身份来源",
                reliableSessionIdKey, bound.getSessionIdKey(), bound.getRemoteAddress());
        closeSessionAsync(bound, SessionCloseReason.RELIABLE_SESSION_CLOSED, 0);
    }

    /**
     * 认领成功时记录绑定（会话上的归属 + 反向索引）。
     * <p>
     * <b>为什么要先摘旧键</b>：同一条 UDP 会话可以<b>再次认领</b>（客户端重登后拿新票，见
     * {@code UdpInboundHandler} 里"认领路径不检查 isValidated"那条注释）。若不摘旧键，
     * 旧可靠会话关闭时会把这条 UDP 会话误关 —— 而它此刻属于<b>新</b>会话，正该继续用。
     *
     * @param session         已认领的 UDP 会话
     * @param reliableSession 签发这张票的可靠会话（{@code claim} 返回的那个对象）
     */
    void bindToReliableSession(UdpSessionImpl session, SessionIdentifier reliableSession) {
        int previousKey = session.getClaimedReliableSessionIdKey();
        session.setClaimedReliableSession(reliableSession);
        if (previousKey != -1) {
            sessionByReliableSessionKey.remove(previousKey, session);
        }
        sessionByReliableSessionKey.put(reliableSession.getSessionIdKey(), session);
    }

    /** 本端点的认领窗口（毫秒）；{@link UdpNettyEngine#claimTimeoutMS()} 从它取值，只解析一次。 */
    int claimTimeoutMS() {
        return claimTimeoutMS;
    }

    /**
     * 本端点的"未认领会话"回收超时 = {@code udp.claimTimeoutMS}。
     * <p>
     * <b>为什么不复用 {@code session.validateTimeoutMS}</b>：那个键的语义是"未登录的 TCP/WS
     * 会话能活多久"，取值在代码里是 10s、模板里是 60s、基准配置里是 <b>1 小时</b> ——
     * 复用等于"UDP 的未认领窗口跟着一个语义完全不同的键走"，而基准那份会让未认领会话
     * 占满一小时。理由与取值前提见 {@code UdpConfig#claimTimeoutMS}。
     */
    @Override
    protected long validateTimeoutMS() {
        return claimTimeoutMS;
    }

    /** 被丢弃的未认领数据报数（累计）；排查"客户端一直超时"时先看它。 */
    public long droppedUnclaimedDatagrams() {
        return droppedUnclaimedDatagrams.get();
    }

    /** 记一次"未认领数据报被丢弃"。由入站路径（单线程）调用，计数本身是原子的。 */
    void recordDroppedUnclaimedDatagram() {
        droppedUnclaimedDatagrams.incrementAndGet();
    }

    /** 被丢弃的"归属可靠会话已不在"的数据报数（累计）；排查"玩家掉线后 UDP 还在发"时先看它。 */
    public long droppedOrphanedDatagrams() {
        return droppedOrphanedDatagrams.get();
    }

    /** 记一次"归属可靠会话已不在"的数据报被丢弃。由入站路径（单线程）调用，计数本身是原子的。 */
    void recordDroppedOrphanedDatagram() {
        droppedOrphanedDatagrams.incrementAndGet();
    }

    /**
     * 被丢弃的"无法成帧 / 处理失败"的数据报数（累计）；排查"有包没被处理"时先看它。
     * <p>
     * <b>它不增长</b>说明这条路径没问题；<b>持续增长</b>说明客户端组帧有 bug，或者有人在
     * 用伪造源地址往会话上灌坏包（两者都不该导致掉线，见 {@code UdpInboundHandler} 的注释）。
     */
    public long droppedMalformedDatagrams() {
        return droppedMalformedDatagrams.get();
    }

    /** 记一次"无法成帧 / 处理失败"的数据报被丢弃。由入站路径（单线程）调用，计数本身是原子的。 */
    void recordDroppedMalformedDatagram() {
        droppedMalformedDatagrams.incrementAndGet();
    }

    /** 该对端地址<b>还能用</b>的会话；没有（或正在关闭 / 已关闭）时返回 {@code null}。 */
    public UdpSessionImpl sessionFor(InetSocketAddress peer) {
        UdpSessionImpl session = sessionByPeer.get(peer);
        return isUsable(session) ? session : null;
    }

    /**
     * 会话是否还能收数据。
     * <p>
     * <b>为什么 {@code willClose} 也算"不能用"</b>（2026-10-15 实测踩到）：
     * {@code closeSessionAsync} 是<b>异步</b>的 —— 它<b>立刻</b>把 {@code willClose} 置上，
     * 但真正摘表要等会话处理任务（{@code SESSION_PROCESS_TASK_SCHEDULER_PERIOD_MS = 500ms}）
     * 跑下一轮。这中间（最长 500ms）的判定如果只看 {@code isClosed()}：
     * <ul>
     * <li>会话已经决定要关（空闲踢出 / 可靠通道断了 / 关服），但对端<b>立刻</b>又发了一个
     * 数据报 —— 它会被交给一条正在关闭的会话，而那条会话的输入缓冲马上就要被
     * {@code release()}；</li>
     * <li>更坏的是"已 closed 但还没摘表"那一段：累积器已被 {@code release()}，
     * 再喂就是 {@code IllegalReferenceCountException}（错误信息指向 Netty 引用计数，
     * 完全看不出是会话表没清理）。</li>
     * </ul>
     * 所以两个标记都要看：{@code willClose} 是"已经决定要关"，
     * {@code closed} 是"关完了"。两者都意味着这个会话不能再收数据。
     * <p>
     * <b>D8 之后</b>"半截帧关会话"这条路径已经不存在（坏数据报只丢它自己），
     * 但这条判据仍然必要：其它关闭路径（空闲踢出、{@code RELIABLE_SESSION_CLOSED}、关服）
     * 同样会留下这个窗口。
     */
    private static boolean isUsable(UdpSessionImpl session) {
        return session != null && !session.isClosed() && !session.isWillClose();
    }

    /**
     * 取（或建立）某个对端地址的会话。
     *
     * <p>
     * <b>为什么不是"一次 {@code putIfAbsent} 就完事"</b>（2026-10-15 实测踩到）：
     * {@code putIfAbsent} 只在"表里没有这个对端"时才会把新会话放进去，而
     * "正在关闭 / 已关闭"的旧会话<b>还在表里</b>（摘表是异步的，见 {@link #isUsable}）。
     * 只写 {@code putIfAbsent} 的话，旧会话会被<b>原样返回</b> —— 于是对端重发的第一个数据报
     * 被喂进旧会话：轻则喂进"已经错位的累积器"（半截帧那个场景），重则喂进
     * {@code 已 release} 的累积器（{@code IllegalReferenceCountException}）。
     * 所以这里要分三种情况：没人占 → 占位；占位者还能用 → 复用它；
     * 占位者不能用了 → <b>条件替换</b>成新会话。
     *
     * <p>
     * <b>为什么替换必须是 {@code replace(key, expected, new)}</b>：无条件 {@code put}
     * 会把"另一个线程刚刚建好、已经开始收数据的新会话"覆盖掉（同一对端地址的
     * 第一个数据报可能同时到达两条路径：入站处理与空闲踢人）。
     * 条件替换失败就重试一轮 —— 重试的代价只是一次哈希查找。
     *
     * <p>
     * <b>先占位再检查</b>：被拒绝时只需撤回占位，不会漏计数（{@code checkSession} 只在通过时计数）。
     * 占位成功但检查失败的会话<b>不会</b>留在表里，所以对端下一个数据报会重新走一遍检查。
     *
     * @param channel 该端点的共享 DatagramChannel
     * @param peer    数据报的源地址
     * @return 会话；被连接数 / IP 名单拒绝时返回 {@code null}（调用方丢弃这个数据报）
     */
    UdpSessionImpl openSession(DatagramChannel channel, InetSocketAddress peer) {
        UdpSessionImpl session = new UdpSessionImpl(channel, peer);
        while (true) {
            UdpSessionImpl elder = sessionByPeer.putIfAbsent(peer, session);
            if (elder == null) {
                break;
            }
            if (isUsable(elder)) {
                // 已经有人建好了（或正在建）：什么都不多占，直接用那个。
                return elder;
            }
            // 老的正在关闭 / 已关闭：把它换成新会话。条件替换，避免踩到别处刚建好的新会话。
            if (sessionByPeer.replace(peer, elder, session)) {
                break;
            }
        }
        if (!checkSession(session)) {
            sessionByPeer.remove(peer, session);
            return null;
        }
        addSessionImpl(session);
        return session;
    }

    /**
     * 会话关闭的唯一出口：把对端地址（与归属反向索引）从各自的表里摘掉。
     * <p>
     * 用 {@code remove(key, value)}（条件删除）而不是 {@code remove(key)}：同一个地址
     * 可能已经建了<b>新</b>会话（重连），无条件删会把新会话一起删掉 ——
     * 于是"重连后的第一个数据报"永远找不到会话，表现是每隔一次重连就丢一轮消息。
     * 反向索引同理：同一条可靠会话可能已经绑到<b>新</b>的 UDP 会话上（客户端换源端口重连）。
     */
    @Override
    protected void onSessionClosed(SessionImpl sessionImpl) {
        if (sessionImpl instanceof UdpSessionImpl) {
            UdpSessionImpl session = (UdpSessionImpl) sessionImpl;
            sessionByPeer.remove(session.getRemoteAddress(), session);
            int reliableSessionIdKey = session.getClaimedReliableSessionIdKey();
            if (reliableSessionIdKey != -1) {
                sessionByReliableSessionKey.remove(reliableSessionIdKey, session);
            }
        }
    }
}
