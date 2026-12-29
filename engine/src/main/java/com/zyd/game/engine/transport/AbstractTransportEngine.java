package com.zyd.game.engine.transport;

import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;
import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.constants.ConfigConst;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.api.message.Response;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.handler.ssl.SslContext;

import java.net.InetSocketAddress;
import java.util.List;
import com.zyd.game.engine.session.ISessionManager;
import com.zyd.game.engine.session.SessionImpl;
import com.zyd.game.engine.session.SessionOwnershipListener;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.transport.tls.TlsContextFactory;

/**
 * 传输引擎抽象基类，基于 Netty 实现TCP/WebSocket服务端。
 * <p>
 * 作为 {@link Command} 参与服务器生命周期：
 * <ul>
 *   <li>启动时：初始化SessionManager，配置并绑定Netty ServerBootstrap</li>
 *   <li>关闭时：关闭自己的监听 Channel，回滚SessionManager，归还共享的 event loop 组</li>
 * </ul>
 * <p>
 * <b>event loop 组是进程内共享的</b>（{@link TransportEventLoopGroups}，2026-10-14 起）：
 * 多个传输引擎（例如 TCP + WebSocket）复用同一组 "1 boss + N worker" 线程，
 * 不再各起一组。所以<b>关闭本引擎不等于关闭那组线程</b> —— 见 {@link #_rollbackOnce()}。
 * <p>
 * 自动检测 Linux Epoll 可用性，优先使用 Epoll 以获得更高性能（判定与建组都在
 * {@link TransportEventLoopGroups} 里做一次）。
 * <p>
 * <b>端点规格是构造参数</b>（2026-10-14 改成 {@link TransportEndpoint}）：端口与"要不要 TLS"
 * 都由 {@code TransportManager} 按 {@code transportEngines} 列表逐项传入，引擎不再反查配置。
 * TLS 的上下文在<b>构造期</b>就建好（见 {@link #getSslContext()}）—— 证书配错要在这里炸，
 * 不能等到第一条连接进来才发现。
 * <p>
 * 子类需实现：
 * <ul>
 *   <li>{@link #bind(TransportEventLoopGroups, InetSocketAddress)} - 怎么绑（TCP/WS 用
 *       {@code ServerBootstrap}，UDP 用 {@code Bootstrap}；见该方法的 javadoc）</li>
 *   <li>{@link #createChannelInitializer()} - 提供管线装配（并自行把
 *       {@link #getSslContext()} 插到最前面）</li>
 *   <li>{@link #getSessionManager()} - 提供SessionManager实例</li>
 * </ul>
 * 「用 {@code ServerBootstrap} 起一个每连接一条 Channel 的服务端」这条共同路径已抽成
 * {@link NettyServerTransportEngine}（TCP 与 WebSocket 都继承它）；UDP 直接继承本类，
 * 因为它<b>没有"子连接"</b>这回事。
 *
 * @see com.zyd.game.engine.transport.tcp.TCPNettyEngine
 * @see com.zyd.game.engine.transport.websocket.WebSocketNettyEngine
 */
public abstract class AbstractTransportEngine extends Command {
    protected final GameServerEngine server;
    protected final String logTag;
    protected final ISessionManager sessionManager;
    /**
     * 本端点的规格：端口 + TLS 配置。
     * <p>
     * <b>为什么是构造参数而不是"读某个全局配置键"</b>（2026-10-14 改）：过去两个传输引擎的
     * {@code getPort()} 都返回 {@code config.getTCPSeverPort()}，于是"两个引擎同时服务"
     * 根本不可能 —— 第二个引擎在 {@code bind()} 时报 {@code Address already in use}，
     * 而那个报错看不出是配置问题。端口是<b>每个端点</b>的属性，所以由
     * {@code TransportManager} 按 {@code transportEngines} 列表逐项传入。
     */
    private final TransportEndpoint endpoint;
    /**
     * 服务端 TLS 上下文；{@code null} = <b>本端点跑明文</b>（默认）。
     * <p>
     * <b>在构造期建好</b>：{@code TransportManager} 创建引擎发生在引擎绑定端口之前，
     * 所以证书路径写错时"一个端口都还没绑"就失败了 —— 这正是想要的顺序
     * （见 {@link com.zyd.game.engine.transport.tls.TlsContextFactory} 的红线：
     * 绝不允许"配了 TLS 实际跑明文"）。
     */
    private final SslContext sslContext;
    /** 绑定的服务端 Channel；{@code execute()} 之前为 {@code null}。 */
    private Channel serverChannel;
    /**
     * 进程内<b>共享</b>的一组 event loop（见 {@link TransportEventLoopGroups}）。
     * {@code execute()} 之前与 {@code rollback()} 之后为 {@code null}。
     * <p>
     * <b>为什么不再各起一组</b>（2026-10-14 改）：过去每个引擎各 new "1 boss + N worker"，
     * 于是"TCP + WebSocket 同时对外服务"要多花一个 boss 线程，且 worker 线程的<b>上限</b>按引擎数翻倍
     * （空载实测 2 个引擎：各起一组 13 线程 / Boss×2，共享一组 12 线程 / Boss×1；
     * 每条数据见 {@link TransportEventLoopGroups} 的类注释）。
     * 而 worker 线程数过去是<b>硬编码</b>的 {@code NIO_EVENT_LOOP_THREAD_NUM}、不按核数缩放；
     * 现在它可由 {@code engine.yaml} 的 {@code ioWorkerThreads} 指定（0 = 沿用旧值），
     * 但<b>只在共享组首次创建时生效</b>（组是进程级共享的，见 {@link TransportEventLoopGroups#acquire(int)}）。
     * 在 4 核机器上就是过度订阅。
     * <p>
     * <b>关自己 ≠ 关组</b>：{@code rollback()} 只向共享组<b>归还引用</b>（最后一个归还者才关组），
     * 并<b>显式关掉自己的监听 Channel</b> —— 旧实现靠 {@code shutdownGracefully()} 顺带关掉
     * 监听 socket，共享之后那条路会把另一个还在服务的引擎一起关掉。
     */
    private TransportEventLoopGroups eventLoopGroups;

    protected AbstractTransportEngine(GameServerEngine server, ISessionManager sessionManager, String logTag,
            TransportEndpoint endpoint, List<String> alpnProtocols) {
        this.server = server;
        this.sessionManager = sessionManager;
        this.logTag = logTag;
        this.endpoint = endpoint;
        // TLS 关闭时这里是 null（加密默认关闭）。alpnProtocols 由子类按协议给：
        // 裸 TCP 不声明 ALPN，wss 声明 http/1.1（见 TlsContextFactory 的常量）。
        this.sslContext = TlsContextFactory.createIfEnabled(endpoint.tls(), endpoint.label(), alpnProtocols);
        installOwnershipListener();
    }

    /**
     * 把"会话归属"接给 {@code TransportManager}（P1-4 全局路由索引，2026-12-07）。
     * <p>
     * <b>为什么在这里装</b>：会话的生命周期只有 {@code SessionManager} 知道，而
     * {@code session} 包不能反向依赖 {@code transport} 包 —— 所以由本类注入一个监听实现，
     * 把"建立/关闭"翻译成 {@code TransportManager} 的两次索引操作。
     * <p>
     * <b>构造期注册 this 是否安全</b>：监听器在会话建立（{@code addSessionImpl}）时才会被调用，
     * 而会话只可能在 {@code execute()} 绑定端口之后建立 —— 那时本对象已完整构造。
     * 索引本身只是 {@code ConcurrentHashMap} 写/删，没有回调进本对象。
     * <p>
     * <b>直接 new 引擎的用例</b>（不通过 {@code TransportManager.createTransportEngines}）：
     * 会把归属记到 {@code server.getTransportManager()} 上；那些用例不 {@code execute()}、
     * 不建会话，所以不会产生条目，也不会影响真正在服务的那个管理器。
     */
    private void installOwnershipListener() {
        sessionManager.setOwnershipListener(new SessionOwnershipListener() {
            @Override
            public void onSessionAdded(SessionImpl session) {
                server.getTransportManager().indexSession(AbstractTransportEngine.this, session);
            }

            @Override
            public void onSessionClosed(SessionImpl session) {
                server.getTransportManager().unindexSession(session);
            }
        });
    }

    @Override
    public LifecycleStage stage() {
        return LifecycleStage.TRANSPORT;
    }

    protected abstract ISessionManager getSessionManager();

    /**
     * 执行服务器启动前的 sessionManager 初始化
     */
    protected void preStartSessionManager() throws Throwable {
        sessionManager.execute();
    }

    @Override
    protected void _executeOnce() throws Throwable {
        preStartSessionManager();
        // ioWorkerThreads=0 → 沿用 ConfigConst.NIO_EVENT_LOOP_THREAD_NUM（保持改造前行为）。
        // 负数在 EngineConfig#getIoWorkerThreads 里已经是启动期失败，这里只做 0 的归一化。
        int configuredWorkerThreads = server.getConfig().getIoWorkerThreads();
        int workerThreads = configuredWorkerThreads == 0
                ? ConfigConst.NIO_EVENT_LOOP_THREAD_NUM
                : configuredWorkerThreads;
        TransportEventLoopGroups groups = TransportEventLoopGroups.acquire(workerThreads);
        this.eventLoopGroups = groups;
        InetSocketAddress bindAddress = resolveBindAddress(server.getConfig().getHost(), getPort());
        try {
            // 保留 Channel：配置里写 0 时（OS 分配临时端口）只有它能回答"到底绑到了哪个端口"，
            // 而多引擎并存时"谁监听在哪"必须能从日志里看出来。
            serverChannel = bind(groups, bindAddress);
        } catch (Throwable t) {
            // 绑定失败必须把这一次 acquire 还回去。共享组的计数泄漏不是"自己的资源晚点关"，
            // 而是"别人的资源永远关不掉"：计数永远回不到 0，组再也不会被关闭，
            // 事件循环线程与 direct buffer 一直不释放 —— 而且这条路径不报错也不失败，
            // 只有线程数/内存能看出来（2026-10-14 注入实测：泄漏的组照样跑完、surefire 正常退出）。
            // 旧实现里失败泄漏的是本引擎自己的组，影响范围小。
            this.eventLoopGroups = null;
            groups.release();
            // 我把"哪个端点、哪个地址、怎么查"包进异常：Netty 的原始报错只有
            // "Address already in use: bind"，多端点时看不出是哪一个（2026-11-10 补）。
            throw new IllegalStateException(bindFailureMessage(logTag, bindAddress), t);
        }
        EngineLogger.defaultLog.info("<{}> listening on {}{}", logTag, serverChannel.localAddress(),
                sslContext == null ? " (明文)" : " (TLS)");
    }

    /**
     * 绑定失败时的异常消息：指名端点、地址，并给出可直接照做的排查命令。
     * <p>
     * <b>为什么必须自己拼一条</b>：Netty 抛的是 {@code BindException: Address already in use: bind}，
     * 它不含"哪个端点"也不含端口 —— 多端点配置（TCP + WS + UDP + KCP）时，
     * 读日志的人得自己把地址对回配置项；而"端口被占用"恰恰是上线最常见的启动失败。
     * <p>
     * <b>为什么把命令写进消息</b>：这条消息出现时人正在部署机上，能直接复制执行；
     * 写"请检查端口占用"这种话等于让人再查一遍怎么查。
     * <p>
     * 包内可见 + 纯函数：用例可以直接断言措辞（不必真的制造端口冲突）。
     *
     * @param logTag  端点标签（引擎构造时传入，日志与异常都靠它定位）
     * @param address 实际尝试绑定的地址（含 host 与端口）
     */
    static String bindFailureMessage(String logTag, InetSocketAddress address) {
        String port = address == null ? "?" : String.valueOf(address.getPort());
        return "<" + logTag + "> 绑定 " + address + " 失败。常见原因三条："
                + "① 该端口已被别的进程占用；"
                + "② 本配置里的另一个端点配了同一个端口（端点端口在 transport.yaml 的 transportEngines[].port）；"
                + "③ 端口 < 1024 且当前用户没有绑定权限。"
                + "排查命令：Windows `netstat -ano | findstr :" + port + "`（再按 PID 查进程）；"
                + "Linux `ss -ltnp | grep :" + port + "`。"
                + "改端口只改对应端点的 port —— engine.yaml 的 tcpServerPort 在配了 transportEngines 时不生效。";
    }

    /**
     * 实际绑定的端口；{@code execute()} 之前（或 {@code rollback()} 之后）返回 {@code -1}。
     * <p>
     * 与 {@link #getPort()} 的区别：配置里可以写 {@code 0}（让 OS 分配临时端口，
     * 本地起服务与用例都用它），那时两者不同 —— 运维与用例要看的都是<b>实际</b>端口。
     */
    public int getBoundPort() {
        Channel channel = this.serverChannel;
        if (channel == null || channel.localAddress() == null) {
            return -1;
        }
        return ((InetSocketAddress) channel.localAddress()).getPort();
    }

    /**
     * 由配置的 host 与端口算出监听地址。
     * <p>
     * <b>为什么必须有这一步</b>：2026-10-13 之前这里写的是 {@code new InetSocketAddress(getPort())}
     * —— 那是**通配地址**（0.0.0.0），于是 {@code engine.yaml} 里的 {@code host} 配了也不生效：
     * 把 host 改成 {@code 127.0.0.1} 的人以为"只监听本机"，实际仍对所有网卡开放。
     * 这是安全相关的静默失效（与 IP 黑白名单同类），由 {@code transport/BindAddressTest} 守住。
     * <p>
     * <b>未配置（{@code null} / 空白）→ 通配地址</b>：与改造前行为一致 ——
     * 不能因为"没配"就起不来（那是把"少配一个键"变成启动失败）。
     *
     * @param host 配置里的监听地址，可为 {@code null} / 空白
     * @param port 监听端口
     * @return 监听地址（非 {@code null}）
     */
    static InetSocketAddress resolveBindAddress(String host, int port) {
        if (host == null || host.trim().isEmpty()) {
            return new InetSocketAddress(port);
        }
        return new InetSocketAddress(host.trim(), port);
    }

    /**
     * 本引擎配置的监听端口。
     * <p>
     * <b>不再是抽象方法</b>（2026-10-14）：过去由子类各自实现、且都读同一个全局键
     * {@code tcpServerPort} —— 那正是"两个引擎不可能同时服务"的根因。现在端口是构造参数，
     * 子类不再需要知道它从哪来。
     */
    public final int getPort() {
        return endpoint.port();
    }

    /**
     * 本端点的 TLS 上下文；{@code null} = 明文（默认）。
     * <p>
     * <b>给谁用</b>：子类的 {@link #createChannelInitializer()} 在装配 child pipeline 时
     * 把它插到<b>最前面</b>（{@code pipeline.addFirst(sslContext.newHandler(ch.alloc()))}）。
     * 传 {@code null} 给 {@code addFirst} 会直接 NPE，所以调用方必须先判空 ——
     * 判空这件事只写一遍（{@code TlsPipeline}），两条通道共用。
     */
    protected final SslContext getSslContext() {
        return sslContext;
    }

    /**
     * 子类提供 ChannelInitializer
     */
    protected abstract ChannelHandler createChannelInitializer();

    /**
     * 用给定的共享 event loop 组绑定监听地址，返回<b>绑定后</b>的监听 Channel。
     * <p>
     * <b>为什么这是一处抽象而不是写在 {@code _executeOnce} 里</b>（2026-10-14 晚）：
     * {@code _executeOnce} 里真正难写的是"共享组的引用计数"那段（bind 失败也必须 {@code release()}），
     * 它必须<b>只有一份</b>；而"怎么绑"是逐协议不同的：
     * <ul>
     * <li>TCP / WebSocket 用 {@code ServerBootstrap} + {@code childHandler(...)} ——
     *     每个子连接一条 Channel，见 {@link NettyServerTransportEngine}；</li>
     * <li>UDP 用 {@code Bootstrap} + {@code handler(...)} —— <b>DatagramChannel 不是 ServerChannel</b>，
     *     用 {@code ServerBootstrap} 会在 bind 时报错；而且一条 Channel 服务全部对端，
     *     没有"子连接"这回事。见 {@code transport.udp.UdpNettyEngine}。</li>
     * </ul>
     *
     * @param groups      进程内共享的 event loop 组（{@link TransportEventLoopGroups#acquire()} 得来）
     * @param bindAddress 已按 {@code engine.yaml} 的 {@code host} 解析好的监听地址
     * @return 监听 Channel（非 {@code null}；{@code getBoundPort()} 要靠它回答实际端口）
     */
    protected abstract Channel bind(TransportEventLoopGroups groups, InetSocketAddress bindAddress)
            throws Throwable;

    /**
     * 本次启动共享的 event loop 组；{@code execute()} 之前与 {@code rollback()} 之后为 {@code null}。
     * <p>
     * <b>给谁用</b>：用例要断言"多个引擎真的共用同一组"（{@code assertSame(boss(), boss())}）与
     * "关掉一个引擎不会把共享组关掉"。放在这里而不是让用例去读某个子类的 {@code bootstrap}：
     * 那会把"共享"这件事变成"只有 ServerBootstrap 系才可观测"。
     */
    protected final TransportEventLoopGroups getEventLoopGroups() {
        return eventLoopGroups;
    }

    /**
     * 发送响应消息
     */
    public void sendResponse(Response response, SessionIdentifier... recipients) {
        if (server.getConfig().enablePrintOutput() && EngineLogger.defaultLog.isDebugEnabled()) {
            if (response.getMessageType() != MessageTypes.PING_PONG || server.getConfig().enablePrintPingPongOutput()) {
                EngineLogger.defaultLog.debug("<{}> << {}, recipients size={} {}", logTag, response,
                        recipients == null ? 0 : recipients.length, recipients);
            }
        }
        if (recipients == null || recipients.length == 0) {
            return;
        }
        // 【先过滤 null】（P1-4，2026-12-07）：getData(n) 会按人数 retain 引用，
        // 而下面的循环会跳过 null 槽位 —— 跳过的那个引用没有任何人 release，就是一次泄漏。
        // 多引擎路由（TransportManager.sendResponse）会把"不属于本引擎"的收件人传进来，
        // 其中允许出现 null，所以过滤必须在这里做一次、且只有这一处。
        SessionIdentifier[] targets = recipients;
        boolean hasNull = false;
        for (SessionIdentifier recipient : recipients) {
            if (recipient == null) {
                hasNull = true;
                break;
            }
        }
        if (hasNull) {
            int count = 0;
            for (SessionIdentifier recipient : recipients) {
                if (recipient != null) {
                    count++;
                }
            }
            if (count == 0) {
                return;
            }
            targets = new SessionIdentifier[count];
            int index = 0;
            for (SessionIdentifier recipient : recipients) {
                if (recipient != null) {
                    targets[index++] = recipient;
                }
            }
        }
        byte messageType = response.getMessageType();
        boolean toMulti = targets.length > 1;
        // P2-1：出站计数（每个响应一次，不是每个收件人一次）。
        server.metrics().onOutboundFrame(messageType, targets.length);
        ByteBuf originalByteBuffer = response.getData(targets.length);
        // 【出站压缩（S3，2026-12-09）：只对"单个收件人 + 该客户端发过压缩帧"生效】
        // 为什么限定单收件人：广播要把同一份缓冲发给 N 个人，而"谁支持压缩"是每会话的；
        // 只要有一个人不支持，整份响应就必须是明文（不能给不同的人发不同字节的同一个响应，
        // 那会破坏"每个收件人看到同一条消息"的语义，也让 getData 的按人数 retain 失去意义）。
        // 请求-响应是绝大多数场景，所以这条限制拿走了收益的大头。
        ByteBuf compressedByteBuffer = null;
        if (targets.length == 1 && endpoint.isCompressionEnabled()) {
            compressedByteBuffer = tryCompress(originalByteBuffer, targets[0]);
        }
        if (compressedByteBuffer != null) {
            // 原缓冲只有 1 个引用（单收件人），复制完就可以释放；不释放等于每次响应漏一份池化内存。
            originalByteBuffer.release();
            originalByteBuffer = compressedByteBuffer;
        }
        // 【不要在这里"合批"】（2026-10-20 实测，两次都更慢）
        // 试过把 N 个收件人合成一个 EventLoop 任务、只 flush 一次：单端点推送从 61 009 掉到
        // 55 474 帧/秒、p50 从 69ms 涨到 1.6s。原因：入站读取与出站写入在【同一条】EventLoop 上，
        // 一个长任务会把读阻塞住 —— ACK 读不到 → 对端以为丢包 → 重传放大 → 队列越积越长。
        // 结论：在这套"一个端点一条 Channel、读写同线程"的结构里，**短任务优于长任务**。
        // 数据与两次实验的对照见 archive/module-docs/windowbench/own-engine-baseline-experiments-2026-10.md 十一·二·六。
        for (int i = 0; i < targets.length; i++) {
            SessionIdentifier recipient = targets[i];
            ByteBuf byteBuffer = toMulti && (i < targets.length - 1) ? originalByteBuffer.asReadOnly() : originalByteBuffer;
            sessionManager.sendResponseToSession(byteBuffer, recipient, messageType, null);
        }
    }

    /**
     * 尝试把响应帧压成压缩外层（S3）。返回 {@code null} = 不压，调用方发原帧。
     *
     * <p>
     * <b>三个前置条件缺一不可</b>：端点开了 {@code compression.enabled}（调用方已判）、
     * 该会话的对端发过 103、且压缩后确实更小（{@link ResponseFrameCompressor} 判）。
     * 第三条不是优化而是<b>正确性</b>：压缩外层多 5 字节头，小包压完会更大。
     *
     * <p>
     * <b>为什么复制成 {@code byte[]} 再压</b>：Deflate 需要连续输入，而 {@code getData} 返回的是
     * {@code CompositeByteBuf}（头 + 体两段）。复制的代价是一次 {@code bodyLength} 的拷贝，
     * 而它只在"真的会压"的路径上发生。
     */
    private ByteBuf tryCompress(ByteBuf frame, SessionIdentifier recipient) {
        Session session = sessionManager.getSessionImpl(recipient);
        if (!(session instanceof SessionImpl) || !((SessionImpl) session).peerSupportsCompression()) {
            return null;
        }
        int frameLength = frame.readableBytes();
        byte[] bytes = new byte[frameLength];
        frame.getBytes(frame.readerIndex(), bytes);
        byte[] compressed = ResponseFrameCompressor.compressIfWorth(bytes, endpoint.compression());
        if (compressed == null) {
            return null;
        }
        ByteBuf out = io.netty.buffer.PooledByteBufAllocator.DEFAULT.directBuffer(compressed.length);
        out.writeBytes(compressed);
        return out;
    }

    /**
     * 停止接受<b>新</b>连接（P2-2 优雅停服：DRAINING 的第一步）。
     * <p>
     * <b>幂等</b>：重复调用（先 drain、再 rollback）第二次只会看到 {@code serverChannel == null}，
     * 不报错 —— 这正是"drain 与 rollback 都要能关监听"的前提。
     * <p>
     * <b>不动已建立的连接</b>：它们要继续服务到宽限期结束，由随后的
     * {@code sessionManager.rollback()} 统一关闭（见 {@link #_rollbackOnce()}）。
     */
    public void stopAcceptingNewConnections() {
        Channel channel = this.serverChannel;
        if (channel == null) {
            return;
        }
        EngineLogger.shutdownLog.info("<{}> 优雅停服：停止接受新连接（端口 {}）", logTag, getBoundPort());
        closeServerChannel();
    }

    @Override
    protected void _rollbackOnce() {
        EngineLogger.shutdownLog.debug("<{}> engine begin shutdown! ", logTag);
        closeServerChannel();
        sessionManager.rollback();
        TransportEventLoopGroups groups = this.eventLoopGroups;
        this.eventLoopGroups = null;
        if (groups != null) {
            // P1-1：在每个 EventLoop 线程上 end() 本线程的 Inflater/Deflater native 资源，
            // 否则共享 EventLoop 长期存活时 native 内存不回落。
            for (io.netty.util.concurrent.EventExecutor loop : groups.worker()) {
                loop.execute(CompressedEnvelope::releaseThreadLocal);
                loop.execute(ResponseFrameCompressor::releaseThreadLocal);
            }
            groups.release();
        }
        EngineLogger.shutdownLog.debug("<{}> engine shutdown completed! ", logTag);
    }

    /**
     * 关掉<b>本引擎自己</b>的监听 Channel（停止接受新连接）。
     * <p>
     * <b>为什么必须显式关</b>：改造前监听 socket 是随 boss 组的 {@code shutdownGracefully()}
     * 一起关掉的，而 event loop 组共享之后 boss 组归<b>全体引擎</b>所有 —— 再走那条路会把
     * 另一个还在服务的引擎一起关掉。所以"停止接受新连接"必须由每个引擎自己负责，
     * 这也是"关自己 ≠ 关组"里属于<b>自己</b>的那一半。
     * <p>
     * <b>已建立的连接不在这里关</b>：它们由下一步的 {@code sessionManager.rollback()}
     * 逐个关会话（{@code SessionImpl.close()} → {@code channel.close()}）负责，与改造前一致。
     */
    private void closeServerChannel() {
        Channel channel = this.serverChannel;
        if (channel == null) {
            return;
        }
        this.serverChannel = null;
        try {
            channel.close().sync();
        } catch (InterruptedException e) {
            // 恢复中断标志，理由同 TransportEventLoopGroups.shutdownOne：
            // 吞掉它会让"关服时被中断"这条路径静默失效。
            Thread.currentThread().interrupt();
            EngineLogger.shutdownLog.warn("<{}> interrupted while closing server channel", logTag, e);
        }
    }
}