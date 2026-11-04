package com.zyd.game.engine.transport;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.session.ISessionManager;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;

import java.net.InetSocketAddress;
import java.util.List;

/**
 * 「用 {@code ServerBootstrap} 起一个每连接一条 Channel 的服务端」这条共同路径。
 *
 * <h2>为什么要有这一层（2026-10-14 晚）</h2>
 * 加 UDP 之前，{@link AbstractTransportEngine} 里直接写着 {@code ServerBootstrap} + {@code childHandler}。
 * 而 UDP <b>用不了</b> {@code ServerBootstrap}：{@code DatagramChannel} 不是 {@code ServerChannel}，
 * {@code bind()} 会直接失败；而且一条 DatagramChannel 服务全部对端，没有"子连接"这个概念。
 * <p>
 * 所以把"怎么绑"抽成 {@link AbstractTransportEngine#bind(TransportEventLoopGroups, InetSocketAddress)}
 * 之后，{@code ServerBootstrap} 这条实现落在本类里，TCP 与 WebSocket 继承它，
 * UDP 直接继承 {@link AbstractTransportEngine}。这样：
 * <ul>
 *   <li>共享 event loop 组的<b>引用计数</b>（acquire / 失败也要 release / rollback 里 release）
 *       仍然只有一份，在 {@code AbstractTransportEngine._executeOnce} 里；</li>
 *   <li>{@code ServerBootstrap} 只出现在真正需要它的地方，UDP 不会背着一个用不到的字段
 *       （那正是"看起来像配置、其实没人读"的同类问题）。</li>
 * </ul>
 *
 * <h2>并发约定</h2>
 * {@code bootstrap} 是每个引擎实例私有的；{@link #bind} 只在 {@code execute()} 里被调一次
 * （引擎是单次语义的 {@code Command}），不保证并发安全，也不需要。
 *
 * @see com.zyd.game.engine.transport.tcp.TCPNettyEngine
 * @see com.zyd.game.engine.transport.websocket.WebSocketNettyEngine
 */
public abstract class NettyServerTransportEngine extends AbstractTransportEngine {

    /**
     * 本引擎的引导器。
     * <p>
     * <b>为什么暴露给子类与同包用例</b>：子类的用例要读"绑到了哪个地址"与
     * "用的是不是共享的那组 event loop"（{@code config().group()} / {@code childGroup()}）。
     * 后者在 {@link AbstractTransportEngine#getEventLoopGroups()} 上也有，
     * 但"bootstrap 真的被配上了"这件事只能从这里看出来。
     */
    protected final ServerBootstrap bootstrap = new ServerBootstrap();

    protected NettyServerTransportEngine(GameServerEngine server, ISessionManager sessionManager,
            String logTag, TransportEndpoint endpoint, List<String> alpnProtocols) {
        super(server, sessionManager, logTag, endpoint, alpnProtocols);
    }

    /**
     * 绑定监听：{@code channel} 按 {@link TransportEventLoopGroups#isEpoll()} 选 epoll 或 NIO，
     * {@code childHandler} 由子类提供（子连接建立时装配管线）。
     * <p>
     * <b>不在这里 catch</b>：绑定失败的处置（把这一次 acquire 还回去）由
     * {@code AbstractTransportEngine._executeOnce} 统一负责 —— 那份逻辑必须只有一份，
     * 否则"某一条传输漏了 release"就会变成计数永不归零、组永不关闭，而且不报错。
     */
    @Override
    protected Channel bind(TransportEventLoopGroups groups, InetSocketAddress bindAddress) throws Throwable {
        bootstrap.channel(groups.isEpoll() ? EpollServerSocketChannel.class : NioServerSocketChannel.class);
        bootstrap.group(groups.boss(), groups.worker())
                .localAddress(bindAddress)
                .childHandler(createChannelInitializer());
        return bootstrap.bind().sync().channel();
    }
}
