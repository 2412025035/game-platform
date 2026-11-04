package com.zyd.game.engine.transport;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.session.ISessionManager;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelOption;
import io.netty.channel.FixedRecvByteBufAllocator;
import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollChannelOption;
import io.netty.channel.epoll.EpollDatagramChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;

import java.net.InetSocketAddress;
import java.util.List;

/**
 * 「用 {@code Bootstrap} 起一条<b>服务全部对端</b>的 DatagramChannel」这条共同路径。
 *
 * <h2>为什么要有这一层（2026-10-15）</h2>
 * UDP <b>用不了</b> {@link NettyServerTransportEngine}：{@code DatagramChannel} 不是
 * {@code ServerChannel}，{@code ServerBootstrap.bind()} 会直接失败；而且一条 DatagramChannel
 * 服务全部对端，没有"子连接"这个概念（因此也没有 {@code childHandler}）。
 * <p>
 * 与 {@code NettyServerTransportEngine} 一样，这一层存在的理由是<b>实现细节需要包内可见的东西</b>：
 * {@code bind()} 要读 {@link TransportEventLoopGroups}（它是包内可见类型，{@code transport.udp}
 * 里的子类<b>连类型名都写不出来</b>，实测 javac 报"在不可访问的类或接口中定义"），
 * 所以"怎么绑"这条实现必须留在本包。
 * 换句话说：{@code transport} 包 = "绑在哪 + 用哪组线程"，{@code transport.udp} 包 = UDP 协议细节。
 *
 * <h2>为什么只给 worker 组</h2>
 * UDP 没有 accept 阶段，boss 组用不上 —— 给它一个只挂 worker 组的 {@code Bootstrap}
 * 才是"共享一组 event loop"的正确用法（那条共享与引用计数逻辑仍只有一份，在
 * {@link AbstractTransportEngine#_executeOnce()} 里）。
 *
 * <h2>接收缓冲必须显式设（"大消息静默消失"的唯一防线）</h2>
 * Netty 的 {@code DatagramChannel} 默认用 {@code FixedRecvByteBufAllocator(2048)}，
 * <b>超出部分被静默丢弃</b>（内核把数据报截断到 2048，Netty 不报错）。
 * 表现不是"收到错误"，而是"发大消息的对端被关掉会话"（截断后长度前缀指向的字节永远等不到，
 * 于是 {@code UdpInboundHandler} 判成半截帧）。所以这里必须按
 * {@code transportEngines[].udp.maxDatagramBytes} 显式设成够装下一个合法帧的值 ——
 * 取值与校验见 {@code transport.udp.UdpNettyEngine#resolveMaxDatagramBytes}。
 *
 * <h2>并发约定</h2>
 * {@code bind()} 只在 {@code execute()} 里被调一次（引擎是单次语义的 {@code Command}），
 * 不保证并发安全，也不需要；{@code maxDatagramBytes} 是构造后只读的字段。
 *
 * @see com.zyd.game.engine.transport.udp.UdpNettyEngine
 */
public abstract class NettyDatagramTransportEngine extends AbstractTransportEngine {

    /**
     * 单个数据报的接收上限（字节）。由子类在构造期从配置解析并校验（见类注释）。
     * <p>
     * 只在 {@code bind()} 里被读一次 —— 但它决定的是"运行期能不能收到大消息"，
     * 所以取值错误的后果（静默截断）必须在启动期挡住，而不是运行时才发现。
     */
    private final int maxDatagramBytes;

    /** 是否开 {@code SO_REUSEPORT}（同端口多 Channel）。构造期已校验"开就必须是 epoll"。 */
    private final boolean reusePort;

    /** 是否开 {@code UDP_GRO}（一次读返回多个数据报）。构造期已校验"开就必须是 epoll"。 */
    private final boolean udpGro;

    protected NettyDatagramTransportEngine(GameServerEngine server, ISessionManager sessionManager,
            String logTag, TransportEndpoint endpoint, List<String> alpnProtocols, int maxDatagramBytes,
            boolean reusePort, boolean udpGro) {
        super(server, sessionManager, logTag, endpoint, alpnProtocols);
        this.maxDatagramBytes = maxDatagramBytes;
        this.reusePort = reusePort;
        this.udpGro = udpGro;
    }

    /**
     * <b>配了 Linux-only 的 socket 选项就必须真的生效</b>：拿不到 epoll 时启动期失败。
     * <p>
     * 为什么不能"降级成不开"：那会让 {@code reusePort: true} / {@code gro: true} 变成一句假前提 ——
     * 运维以为"一个端口吃多核"已经开了，而实际还是一条 DatagramChannel 一个线程在收，
     * 表现只是"吞吐上不去"。这与本仓库对 TLS 的红线是同一条判据：
     * <b>配了必须生效，绝不静默退回</b>（对照 {@code transport.yaml} 里 tls 段的行为）。
     * <p>
     * 报错里带 {@code Epoll.unavailabilityCause()}：Windows 上必然为 false（那不是配置错误），
     * Linux 上为 false 通常意味着 {@code netty.epoll.classifier} 与目标架构不一致 ——
     * 两者都要让人一眼看出来，而不是去查配置。
     *
     * @param endpoint 出错的端点（报错点名用）
     * @param key      配置键（例如 {@code udp.reusePort}）
     * @param effect   这个选项本该带来什么（报错里说清"你以为会发生什么"）
     */
    protected static void requireEpollFor(TransportEndpoint endpoint, String key, String effect) {
        if (Epoll.isAvailable()) {
            return;
        }
        Throwable cause = Epoll.unavailabilityCause();
        throw new IllegalStateException("<NettyDatagramTransportEngine> " + endpoint.label()
                + " 配了 " + key + "（" + effect + "），但本机跑不上 epoll（当前已回退 NIO）。"
                + " 这个选项只在 Linux/epoll 上有效，静默忽略会让它变成一句假前提。"
                + " 请删掉这一项，或在 Linux 上确认 netty-transport-native-epoll 的原生库可用"
                + "（classifier 要与目标架构一致：linux-x86_64 / linux-aarch64）。"
                + " 取不到 epoll 的原因：" + cause);
    }

    /**
     * 绑定监听：只用共享组的 worker（UDP 没有 accept 阶段），
     * channel 按 {@link TransportEventLoopGroups#isEpoll()} 选 epoll 或 NIO，
     * {@code handler} 由子类提供（一条 Channel 装配一次管线，不是每条连接一次）。
     * <p>
     * <b>不在这里 catch</b>：绑定失败的处置（把这一次 acquire 还回去）由
     * {@code AbstractTransportEngine._executeOnce} 统一负责 —— 与 TCP 侧同一个理由。
     */
    @Override
    protected Channel bind(TransportEventLoopGroups groups, InetSocketAddress bindAddress) throws Throwable {
        Bootstrap bootstrap = new Bootstrap();
        bootstrap.group(groups.worker())
                .option(ChannelOption.RCVBUF_ALLOCATOR, new FixedRecvByteBufAllocator(maxDatagramBytes))
                .channel(groups.isEpoll() ? EpollDatagramChannel.class : NioDatagramChannel.class)
                .handler(createChannelInitializer());
        // 这两个选项必须在 bind 之前设（SO_REUSEPORT 是"绑定时"的语义，绑完再设无效）。
        // 走到这里时 groups.isEpoll() 必然为 true —— 构造期 requireEpollFor 已经挡住了反例；
        // 这个判断只是防御（若将来有人绕过构造器直接改配置）。
        if (groups.isEpoll()) {
            if (reusePort) {
                bootstrap.option(EpollChannelOption.SO_REUSEPORT, true);
            }
            if (udpGro) {
                bootstrap.option(EpollChannelOption.UDP_GRO, true);
            }
        }
        Channel channel = bootstrap.bind(bindAddress).sync().channel();
        afterBind(channel);
        return channel;
    }

    /**
     * 绑定成功后的钩子（默认什么都不做）。
     * <p>
     * <b>为什么需要它</b>：KCP 引擎要在<b>这条 Channel 的 EventLoop</b> 上起一个“推进时钟”的
     * 定时器（KCP 状态必须单线程访问，见 {@code transport.kcp.KcpNettyEngine}）。而
     * {@code TransportEventLoopGroups} 是 {@code transport} 包的包内可见类型 ——
     * {@code transport.kcp} 里的子类<b>连 bind 的签名都写不出来</b>（与 UDP 同一处限制）。
     * 所以“拿到 Channel 之后要做什么”必须留成这个包内的钩子，而不是让子类覆写 {@code bind}。
     * <p>
     * <b>调用时机</b>：端口已经绑好、Channel 已注册到 EventLoop；此时
     * {@code channel.eventLoop()} 可用。钩子抛异常会让整个启动失败（那是对的：
     * 定时器起不来的 KCP 端点等于“永远不重传”）。
     *
     * @param channel 刚绑定的监听 Channel（非 {@code null}）
     */
    protected void afterBind(Channel channel) {
    }
}
