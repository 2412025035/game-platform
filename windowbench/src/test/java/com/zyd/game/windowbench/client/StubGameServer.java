package com.zyd.game.windowbench.client;

import com.zyd.game.windowbench.fleet.Scripts;
import com.zyd.game.windowbench.fleet.sworn.Backdoor;
import com.zyd.game.windowbench.fleet.sworn.SwornProtocol;
import com.zyd.game.protobuf.support.ProtobufMessage;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;

/**
 * 本地"替身游戏服"：真的 WebSocket 服务端 + 真的协议帧 + 真的 Protobuf，只是业务逻辑由测试指定。
 * <p>
 * 为什么要造一个真的服务端（而不是继续用 {@link LoopbackTransport}）：
 * 回环载体验证的是"上层状态机对不对"，验证不了"<b>字节在最前面那一层有没有被 WS 改掉</b>" ——
 * 而 WS 恰恰是最容易出问题的一层（帧边界、二进制 vs 文本、握手失败、粘包合并）。
 * 所以这里把整条链路（Netty WS → 长度前缀 → msgType → cmd → Protobuf）在本地完整走一遍，
 * 真实服务器上剩下的就只有"业务逻辑是否与生产一致"这一件事了。
 *
 * <h2>它也是个演练场</h2>
 * 压测脚本可以先用它跑通、确认脚本编排没问题，再指向真实游戏服。这样"脚本写错了"和
 * "服务器扛不住"这两个完全不同的问题不会混在一起。
 */
public final class StubGameServer implements AutoCloseable {

    /**
     * 一条请求的上下文：<b>这条请求是谁发的</b>。
     *
     * <h2>为什么需要它</h2>
     * 老的应答签名只有 {@code (cmd, request)} —— 对"所有玩家一视同仁"的替身够用，
     * 但多玩家交互（A 建队 → B 加入）必须区分"这是 A 还是 B"：建队要记到 A 名下、
     * 申请要记到 B 名下、拉申请列表只有 A（队长）能拉到。
     * 不区分的话，两个玩家的请求会互相串（A 建的队被算到 B 头上），
     * 而那种替身会"看起来通过"却验证不了任何东西。
     *
     * @param cmd     命令号
     * @param request 请求消息
     * @param userId  这个连接对应的用户 id（登录时按账号分配；登录之前是 0）
     */
    public record RequestContext(String cmd, ProtobufMessage request, long userId) {
    }

    /**
     * 带上下文的应答逻辑。
     * <p>
     * 与 {@link BiFunction} 版本并存而不是替换它：绝大多数替身不需要知道"谁发的"，
     * 强制它们都写一遍 {@code ctx.request()} 只会增加噪声。
     */
    @FunctionalInterface
    public interface Responder {
        ProtobufMessage respond(RequestContext ctx);
    }

    /**
     * 默认路径：与生产一致（gameclient 连的就是 {@code /ws}）。
     */
    public static final String DEFAULT_PATH = "/ws";

    private final EventLoopGroup bossGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
    private final EventLoopGroup workerGroup = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
    private final Channel serverChannel;
    private final PbCodec codec;
    private final Map<String, AtomicLong> receivedByCmd = new ConcurrentHashMap<>();
    private final AtomicInteger connections = new AtomicInteger();
    private final AtomicLong bytesReceived = new AtomicLong();
    /** 当前活着的连接通道：服务端主动推送要用。 */
    private final java.util.Set<Channel> liveChannels = ConcurrentHashMap.newKeySet();
    private volatile BiFunction<String, ProtobufMessage, ProtobufMessage> responder;
    /** 带上下文的应答逻辑；设了它就优先于 {@link #responder}。 */
    private volatile Responder contextualResponder;
    /**
     * 账号 → userId 的稳定映射：多玩家交互的替身靠它区分"A 还是 B"。
     * <p>
     * 按<b>账号</b>而不是按连接分配：重连后同一个账号必须还是同一个 userId，
     * 否则"重新登录的玩家"在替身里会变成另一个人，队伍归属就乱了。
     */
    private final Map<String, Long> userIdByAccount = new ConcurrentHashMap<>();
    private final AtomicLong nextUserId = new AtomicLong(17_000_000L);
    /** {@link #swornTeamPair} 用的有状态结义模型；别的替身是 null。 */
    private SwornTeamPairModel teamModel;

    /**
     * @param codec   用来解析请求、编码响应（与压测端同一套，所以协议一致性由它保证）
     * @param port    监听端口；0 表示由系统分配
     * @param path    WS 路径
     * @param responder 收到 (cmd, 请求消息) 时的应答逻辑；返回 null 表示"故意不回"
     *                  （用来验证压测端的超时/重连行为）
     */
    public StubGameServer(PbCodec codec, int port, String path,
                          BiFunction<String, ProtobufMessage, ProtobufMessage> responder) throws Exception {
        this.codec = codec;
        this.responder = responder;
        ServerBootstrap bootstrap = new ServerBootstrap();
        bootstrap.group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .option(ChannelOption.SO_BACKLOG, 128)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline()
                                .addLast("http", new HttpServerCodec())
                                .addLast("aggregator", new HttpObjectAggregator(65536))
                                .addLast("ws", new WebSocketServerProtocolHandler(path,
                                        WebSocketTransport.DEFAULT_MAX_FRAME_BYTES))
                                .addLast("bench", new ServerHandler());
                    }
                });
        serverChannel = bootstrap.bind(new InetSocketAddress("127.0.0.1", port)).sync().channel();
    }

    /**
     * 建一个替身服务器，默认应答"登录成功"。
     */
    public static StubGameServer loginOk(PbCodec codec) throws Exception {
        return new StubGameServer(codec, 0, DEFAULT_PATH, (cmd, request) -> {
            if (!PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                return null;
            }
            return loginResponse(codec, cmd, request);
        });
    }

    /**
     * 建一个"能应付结义模块业务消息"的替身服务器：登录 + 后门（999_0 / 999_4）+ 建队 + 三条结义读。
     * <p>
     * 用于压测舰队（{@code PlayerFleet}）的端到端验证 —— 舰队要跑真实脚本，
     * 替身服务器就必须真的应答那些 cmd，否则测出来全是超时，验证不到任何东西。
     * <p>
     * 建队（80_2）必须应答：{@code sworn-read} 在 {@code onLoggedIn} 里先建队，
     * 替身服务器不回它的话，每个玩家都会在第一件事上超时。
     * <p>
     * 后门（{@link Backdoor#CMD_THING_ADD} / {@link Backdoor#CMD_MAIN_FB_CHANGE_PROGRESS}）
     * 也要应答：{@code sworn-ready} 在 {@code onLoggedIn} 里先养成账号。
     * 替身服务器在这里只回"成功"，不校验参数内容 —— 参数正确性由
     * {@code BackdoorScriptTest} 单独断言（那里直接检查替身收到的请求字段）。
     */
    public static StubGameServer swornOk(PbCodec codec) throws Exception {
        return new StubGameServer(codec, 0, DEFAULT_PATH, (cmd, request) -> {
            if (PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                return loginResponse(codec, cmd, request);
            }
            if (Backdoor.CMD_THING_ADD.equals(cmd)
                    || Backdoor.CMD_MAIN_FB_CHANGE_PROGRESS.equals(cmd)
                    || SwornProtocol.CMD_CREATE_TEAM.equals(cmd)
                    || SwornProtocol.CMD_INFO.equals(cmd)
                    || SwornProtocol.CMD_TEAM_SHARDING.equals(cmd)
                    || SwornProtocol.CMD_RECOMMEND.equals(cmd)) {
                ProtobufMessage ok = ProtobufMessage.create(codec.responseClass(cmd));
                ok.putInt("resultConst", 1);
                return ok;
            }
            return null;
        });
    }

    /**
     * 构造一条"登录成功"响应。
     * <p>
     * 公开给用例复用（{@link #setResponder} 是整体替换，用例想在自己造的应答里
     * 保留登录成功，就只能自己拼一份）。各用例各拼一份的后果是登录响应一改，
     * 只有一部分用例跟着改 —— 而没改的那些会以"登录失败"的形式失败，
     * 看起来像舰队的问题。
     */
    public static ProtobufMessage loginResponse(PbCodec codec, String cmd, ProtobufMessage request) {
        return loginResponse(codec, cmd, request, 100001L);
    }

    /**
     * 构造一条"登录成功"响应，并指定这个连接的用户 id。
     * <p>
     * 多玩家交互的替身必须给不同玩家<b>不同的 userId</b>：服务端就是按 userId 区分"A 还是 B"的
     * （建队记在谁名下、申请是谁提的、谁有资格当队长）。都回同一个 id 的替身会让
     * "A 建的队"和"B 的申请"落成同一个人，于是那种替身能跑通却验证不了任何东西。
     *
     * @param userId 本连接的用户 id（由 {@link #userIdOf} 按账号分配，重连后不变）
     */
    public static ProtobufMessage loginResponse(PbCodec codec, String cmd, ProtobufMessage request,
                                                long userId) {
        ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
        response.putInt("resultConst", PbCodec.LOGIN_RESULT_SUCCESS);
        response.putLong("rqstMsgSeed", 42L);
        response.putLong("userId", userId);
        response.putInt("zoneId", request.getInt("zoneId"));
        response.putString("zoneName", "stub-zone");
        return response;
    }

    /**
     * 与 {@link #swornOk} 相同，但 {@code 80_16}（获取可邀请成员）的响应按真实服务端的行为构造。
     * <p>
     * 为什么要单独一个工厂：服务端 {@code SwornHandler.getRecommendSwornUsers} 的<b>成功路径不写
     * {@code resultConst}</b>（只写 {@code recommendList}），失败路径才写 ——
     * 而同文件其它处理器（{@code getSwornInfo} 等）成功路径都会写 {@code ResultConst.SUCCESS}。
     * 这个不一致实测让压测端把 10 个玩家的 {@code 80_16} 全判成业务失败（{@code resultConst=0}），
     * 业务成功率被压到 66.7%，看起来像服务端坏了。
     * <p>
     * 所以替身服务器必须能复刻这个形状，否则压测端"只在字段在场时校验"的判定就没有用例守住。
     *
     * @param omitResultConst {@code true} 复刻成功路径（不写返回码）；{@code false} 写返回码
     * @param resultConst     仅在 {@code omitResultConst=false} 时使用（可用来模拟失败路径，如 176005）
     */
    public static StubGameServer swornRecommend(PbCodec codec, boolean omitResultConst, int resultConst)
            throws Exception {
        return new StubGameServer(codec, 0, DEFAULT_PATH, (cmd, request) -> {
            if (PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                return loginResponse(codec, cmd, request);
            }
            if (Backdoor.CMD_THING_ADD.equals(cmd)
                    || Backdoor.CMD_MAIN_FB_CHANGE_PROGRESS.equals(cmd)
                    || SwornProtocol.CMD_CREATE_TEAM.equals(cmd)
                    || SwornProtocol.CMD_INFO.equals(cmd)
                    || SwornProtocol.CMD_TEAM_SHARDING.equals(cmd)
                    || SwornProtocol.CMD_RECOMMEND.equals(cmd)) {
                ProtobufMessage ok = ProtobufMessage.create(codec.responseClass(cmd));
                if (SwornProtocol.CMD_RECOMMEND.equals(cmd) && omitResultConst) {
                    // 成功路径：真实服务端只写 recommendList。这里连列表都不写也没关系 ——
                    // 压测端判定的是"有没有错误码"，不是"列表里有没有人"。
                    return ok;
                }
                ok.putInt("resultConst",
                        SwornProtocol.CMD_RECOMMEND.equals(cmd) ? resultConst : 1);
                return ok;
            }
            return null;
        });
    }

    /**
     * 复刻"后门效果还没生效"的竞态：前 {@code failTimes} 次问"业务开放判定"时回
     * {@code 176012}（业务未开放），之后回成功。
     * <p>
     * 实测背景：{@code sworn-ready} 先发后门（{@code 999_0} 加主公经验、{@code 999_4} 跳主线）
     * 再发 {@code 80_2}，而"后门效果被业务开放判定看到"有延迟 —— 30 个玩家并发时每次都有
     * 2~4 个玩家在 {@code 80_2} 上收到 {@code 176012}（两次实测分别是 2 个和 4 个，会变），
     * 于是中途退出、整档被判成"前提类退化"，扫描停在 30 档拿不到真实承载量。
     * <p>
     * <b>{@code 80_0} 也必须跟着回 {@code 176012}</b>（2026-09-23 改）：服务端
     * {@code getSwornInfo} 与建队走的是<b>同一个</b>开放条件（{@code LevelOpen} /
     * {@code ChapterOpen}）。若替身只让 {@code 80_2} 失败而 {@code 80_0} 一律成功，
     * 那么"先探测业务是否开放、再建队"的等待逻辑会被这个不一致的替身<b>绕过去</b> ——
     * 用例看着绿，实际什么都没守住。
     * <p>
     * 队伍是<b>有状态</b>的：建队成功之后 {@code 80_0} 才回 {@code 1}（在队里），
     * 否则回 {@code 176005}（不在队里）—— 这样 {@code awaitTeamUsable} 也能在同一个替身上跑通。
     *
     * @param failTimes 前多少次"业务开放判定"回 {@code 176012}；用
     *                  {@code Integer.MAX_VALUE} 表示"永远不开放"
     */
    public static StubGameServer swornCreateTeamOpensLate(PbCodec codec, int failTimes) throws Exception {
        AtomicInteger openPolls = new AtomicInteger();
        AtomicBoolean teamExists = new AtomicBoolean();
        return new StubGameServer(codec, 0, DEFAULT_PATH, (cmd, request) -> {
            if (PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                return loginResponse(codec, cmd, request);
            }
            if (SwornProtocol.CMD_INFO.equals(cmd)) {
                ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
                if (openPolls.incrementAndGet() <= failTimes) {
                    response.putInt("resultConst", 176012);
                } else {
                    response.putInt("resultConst", teamExists.get() ? 1 : 176005);
                }
                return response;
            }
            if (SwornProtocol.CMD_CREATE_TEAM.equals(cmd)) {
                ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
                if (openPolls.get() <= failTimes) {
                    response.putInt("resultConst", 176012);
                } else {
                    teamExists.set(true);
                    response.putInt("resultConst", 1);
                }
                return response;
            }
            if (Backdoor.CMD_THING_ADD.equals(cmd)
                    || Backdoor.CMD_MAIN_FB_CHANGE_PROGRESS.equals(cmd)
                    || SwornProtocol.CMD_TEAM_SHARDING.equals(cmd)
                    || SwornProtocol.CMD_RECOMMEND.equals(cmd)) {
                ProtobufMessage ok = ProtobufMessage.create(codec.responseClass(cmd));
                ok.putInt("resultConst", 1);
                return ok;
            }
            return null;
        });
    }

    /**
     * 只控制 {@code 80_0} 返回码<b>序列</b>的替身：用来验证"等待类"方法（
     * {@code SwornTeamOps.awaitBusinessOpen} / {@code awaitTeamGone}）的
     * <b>报错文案</b>与"等不到就抛"的上界。
     * <p>
     * 为什么需要"序列"而不是一个固定码：这些方法要区分三种情形 ——
     * 一开始就正常（一次都不等）、等一会儿就好（要等且等得到）、永远不好（用尽预算后抛）。
     * 固定码表达不了第一种与第二种的差别。
     *
     * @param infoResults 依次返回的 {@code resultConst}；用完之后一直沿用<b>最后一个</b>值
     */
    public static StubGameServer swornInfoSequence(PbCodec codec, int... infoResults) throws Exception {
        if (infoResults.length == 0) {
            throw new IllegalArgumentException("至少要给一个 80_0 的返回码");
        }
        AtomicInteger polls = new AtomicInteger();
        return new StubGameServer(codec, 0, DEFAULT_PATH, (cmd, request) -> {
            if (PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                return loginResponse(codec, cmd, request);
            }
            if (SwornProtocol.CMD_INFO.equals(cmd)) {
                int index = Math.min(polls.getAndIncrement(), infoResults.length - 1);
                ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
                response.putInt("resultConst", infoResults[index]);
                return response;
            }
            // 其它命令故意不回：这些用例只关心 80_0 上的等待。
            return null;
        });
    }

    /**
     * 结义申请记录的 proto 类型（嵌套消息，不挂在 cmd 上，所以只能按 proto 全名创建）。
     * <p>
     * 名字<b>从映射里推</b>而不是写死：它是被测业务服 proto 的包名，属于对方的数据契约，
     * 写死等于把对方的包名抄进本仓库。{@code 80_13} 的请求类与这条记录在同一个包下，
     * 取它的包名再换末段即可 —— 对方换包名时这里跟着变，不会静默失效。
     */
    private static String swornRequestRecordType(PbCodec codec) {
        String sample = codec.requestClass(SwornProtocol.CMD_JOIN_REQUESTS);
        int dot = sample.lastIndexOf('.');
        if (dot < 0) {
            throw new IllegalStateException("80_13 的请求类名里没有包名: " + sample);
        }
        return sample.substring(0, dot + 1) + "SwornRequestRecord";
    }

    /**
     * <b>有状态的"结义 2 人队"替身</b>：支持"A 建队 → B 申请 → A 同意"的完整闭环。
     *
     * <h2>为什么必须是<b>有状态</b>的</h2>
     * 多玩家交互的验证点是"B 真的进了 A 的队"，而那件事只有<b>跨请求、跨连接</b>的状态
     * 才能表达：A 建队要记下队号与队长、B 的申请要挂到那个队上、A 拉申请列表要能拿到 B、
     * A 同意之后 B 的队号才变成 A 的队号。无状态替身只能"每条都回成功"，
     * 那种替身会让"B 申请了一个不存在的队"也通过 —— 验证不到任何东西。
     *
     * <h2>复刻了哪些生产形状（不复刻的话用例会给出假结论）</h2>
     * <ul>
     *   <li>{@code 80_2} 的响应里<b>没有</b> teamId（只有 {@code resultConst}）——
     *       所以队长必须另读 {@code 80_0} 才能拿到队号，这一步不能省；</li>
     *   <li>{@code 80_13} <b>只在有人申请时才写</b> {@code requestRecordList}，
     *       而它是 repeated 字段 —— 压测端只能靠 {@code getList(...).isEmpty()} 判"有没有人申请"
     *       （对它调 {@code hasValue} 会抛异常）；</li>
     *   <li>{@code 80_13} 只有<b>队长</b>能拉（否则 {@code 176007}）、
     *       {@code 80_15} 会按"目标队不存在 / 已满员 / 重复申请"分别拒绝；</li>
     *   <li>不同玩家有<b>不同的 userId</b>（按账号分配，重连后不变）。</li>
     * </ul>
     *
     * <h2>没有复刻的（诚实边界）</h2>
     * <ul>
     *   <li>{@code 80_8} 在生产是<b>异步</b>的（走跨服 RMI 回调），这里做成同步 ——
     *       所以"同意之后队员入队"的落地延迟<b>测不到</b>；</li>
     *   <li>{@code 176012}（业务未开放）、战区/黑名单等守卫都没模拟：它们的处理已经由
     *       {@code swornCreateTeamOpensLate} 与真实服验证覆盖。</li>
     * </ul>
     */
    public static StubGameServer swornTeamPair(PbCodec codec) throws Exception {
        SwornTeamPairModel model = new SwornTeamPairModel();
        StubGameServer server = new StubGameServer(codec, 0, DEFAULT_PATH, (cmd, request) -> null);
        server.teamModel = model;
        server.setResponder(ctx -> model.respond(codec, ctx));
        return server;
    }

    /**
     * 结义小队的<b>有状态</b>模型：够跑通多玩家交互的闭环，不追求与生产逐条对齐
     * （哪些复刻了、哪些没复刻，见 {@link #swornTeamPair} 的说明）。
     *
     * <h2>并发约定</h2>
     * 被多条连接的 event loop 线程并发访问，所以状态全用并发容器；
     * "读-改-写"的组合（例如"申请列表里有没有我，没有就加"）靠
     * {@link CopyOnWriteArrayList} 的原子方法 + 先查后加实现 —— 在压测规模下
     * 同一队的竞争者最多只有 2 个玩家，不值得为此引入锁。
     */
    static final class SwornTeamPairModel {

        /** 玩家 → 所在小队；没有条目 = 不在队里。 */
        private final Map<Long, Long> teamIdByUser = new ConcurrentHashMap<>();
        /** 小队 → 成员（按加入顺序）。 */
        private final Map<Long, List<Long>> membersByTeam = new ConcurrentHashMap<>();
        /** 小队 → 队长。 */
        private final Map<Long, Long> masterByTeam = new ConcurrentHashMap<>();
        /** 小队 → 待处理的申请（申请人 userId）。 */
        private final Map<Long, List<Long>> requestsByTeam = new ConcurrentHashMap<>();
        private final AtomicLong nextTeamId = new AtomicLong(100);

        ProtobufMessage respond(PbCodec codec, RequestContext ctx) {
            String cmd = ctx.cmd();
            if (PbCodec.CMD_TEST_LOGIN.equals(cmd)) {
                return loginResponse(codec, cmd, ctx.request(), ctx.userId());
            }
            ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
            switch (cmd) {
                case SwornProtocol.CMD_CREATE_TEAM -> createTeam(ctx, response);
                case SwornProtocol.CMD_INFO -> getInfo(ctx, response);
                case SwornProtocol.CMD_QUIT_TEAM -> quitTeam(ctx, response);
                case SwornProtocol.CMD_REQUEST_JOIN -> requestJoin(ctx, response);
                case SwornProtocol.CMD_JOIN_REQUESTS -> listRequests(codec, ctx, response);
                case SwornProtocol.CMD_ACCEPT_JOIN -> acceptJoin(ctx, response);
                case SwornProtocol.CMD_TEAM_SHARDING, SwornProtocol.CMD_RECOMMEND -> response.putInt("resultConst", 1);
                case Backdoor.CMD_THING_ADD, Backdoor.CMD_MAIN_FB_CHANGE_PROGRESS -> response.putInt("resultConst", 1);
                default -> {
                    return null;
                }
            }
            return response;
        }

        private void createTeam(RequestContext ctx, ProtobufMessage response) {
            long teamId = nextTeamId.incrementAndGet();
            teamIdByUser.put(ctx.userId(), teamId);
            masterByTeam.put(teamId, ctx.userId());
            membersByTeam.put(teamId, new CopyOnWriteArrayList<>(List.of(ctx.userId())));
            // 与真实服务端一致：CreateSwornInfoResp 里没有 teamId（只有 resultConst + changeSetId）。
            response.putInt("resultConst", 1);
        }

        private void getInfo(RequestContext ctx, ProtobufMessage response) {
            Long teamId = teamIdByUser.get(ctx.userId());
            if (teamId == null) {
                response.putInt("resultConst", 176005);
                return;
            }
            response.putInt("resultConst", 1);
            response.putLong("swornTeamId", teamId);
        }

        private void quitTeam(RequestContext ctx, ProtobufMessage response) {
            Long teamId = teamIdByUser.remove(ctx.userId());
            if (teamId == null) {
                // 不在队里时返回码不固定（真实服务端也不保证）—— 替身回"不在队里"即可，
                // 压测端对这一步本来就是"只发不校验"。
                response.putInt("resultConst", 176005);
                return;
            }
            List<Long> members = membersByTeam.get(teamId);
            if (members != null) {
                members.remove(ctx.userId());
                if (members.isEmpty()) {
                    membersByTeam.remove(teamId);
                    masterByTeam.remove(teamId);
                    requestsByTeam.remove(teamId);
                }
            }
            response.putInt("resultConst", 1);
        }

        private void requestJoin(RequestContext ctx, ProtobufMessage response) {
            long target = ctx.request().getLong("requestTeamId");
            List<Long> members = membersByTeam.get(target);
            if (members == null) {
                response.putInt("resultConst", 176013);   // SWORN_TEAM_NOT_EXISTS
                return;
            }
            if (members.size() >= 2) {
                response.putInt("resultConst", 176014);   // SWORN_TEAM_PEOPLE_ALREADY_MAX
                return;
            }
            List<Long> requests = requestsByTeam.computeIfAbsent(target,
                    ignored -> new CopyOnWriteArrayList<>());
            if (requests.contains(ctx.userId())) {
                response.putInt("resultConst", 176016);   // ALREADY_REQUEST_JOIN_SWORN_TEAM
                return;
            }
            requests.add(ctx.userId());
            response.putInt("resultConst", 1);
        }

        private void listRequests(PbCodec codec, RequestContext ctx, ProtobufMessage response) {
            Long teamId = teamIdByUser.get(ctx.userId());
            if (teamId == null) {
                response.putInt("resultConst", 176005);
                return;
            }
            if (!Long.valueOf(ctx.userId()).equals(masterByTeam.get(teamId))) {
                response.putInt("resultConst", 176007);   // USER_NOT_TEAM_MASTER
                return;
            }
            List<Long> requests = requestsByTeam.get(teamId);
            // 复刻真实服务端：只在非空时才 putList。
            // 注意压测端侧的读法（repeated 字段不能用 hasValue，只能看 isEmpty）——
            // 见 Scripts#awaitJoinRequest 的说明。
            if (requests != null && !requests.isEmpty()) {
                List<ProtobufMessage> records = new java.util.ArrayList<>(requests.size());
                for (long requester : requests) {
                    ProtobufMessage record = ProtobufMessage.create(swornRequestRecordType(codec));
                    record.putLong("teamId", teamId);
                    record.putLong("requestUserId", requester);
                    records.add(record);
                }
                response.putList("requestRecordList", records);
            }
            response.putInt("resultConst", 1);
        }

        private void acceptJoin(RequestContext ctx, ProtobufMessage response) {
            long requester = ctx.request().getLong("requestUserId");
            Long teamId = teamIdByUser.get(ctx.userId());
            if (teamId == null) {
                response.putInt("resultConst", 176005);
                return;
            }
            List<Long> requests = requestsByTeam.get(teamId);
            if (requests == null || !requests.remove(requester)) {
                response.putInt("resultConst", 176008);   // REQUEST_RECORD_NOT_EXISTS
                return;
            }
            teamIdByUser.put(requester, teamId);
            membersByTeam.get(teamId).add(requester);
            response.putInt("resultConst", 1);
        }

        // ---- 供用例断言"闭环真的发生了"的只读视图 ----

        Map<Long, List<Long>> teams() {
            Map<Long, List<Long>> out = new java.util.TreeMap<>();
            membersByTeam.forEach((teamId, members) -> out.put(teamId, List.copyOf(members)));
            return out;
        }

        long teamIdOf(long userId) {
            Long teamId = teamIdByUser.get(userId);
            return teamId == null ? 0L : teamId;
        }
    }

    /**
     * 结义小队的只读快照（队号 → 成员 userId 列表）。没建这个替身时返回空表。
     * <p>
     * 用例靠它断言"B 真的进了 A 的队"—— 这比断言"两条请求都返回 1"强得多：
     * 后者在"A 建了队、B 申请了<b>另一个</b>队"时也会通过。
     */
    public Map<Long, List<Long>> swornTeams() {
        return teamModel == null ? Map.of() : teamModel.teams();
    }

    /** 某个 userId 所在的结义小队；0 = 不在队里。 */
    public long swornTeamIdOf(long userId) {
        return teamModel == null ? 0L : teamModel.teamIdOf(userId);
    }

    public int port() {
        return ((InetSocketAddress) serverChannel.localAddress()).getPort();
    }

    public String uri() {
        return "ws://127.0.0.1:" + port() + DEFAULT_PATH;
    }

    /**
     * 替换应答逻辑（用例运行中途改行为，例如"先正常回、之后开始不回"）。
     */
    public void setResponder(BiFunction<String, ProtobufMessage, ProtobufMessage> responder) {
        this.responder = responder;
        this.contextualResponder = null;
    }

    /**
     * 替换应答逻辑，并让应答能看到"这条请求是谁发的"（多玩家交互的替身需要）。
     * <p>
     * 两个 setter 是互斥的：后设置的那个生效。让它们同时生效（先试带上下文的、
     * 不认再回退）会让"用例想整体替换行为"变成一件不确定的事。
     */
    public void setResponder(Responder responder) {
        this.contextualResponder = responder;
        this.responder = null;
    }

    /** 本替身已分配的账号 → userId 映射（多玩家交互的用例断言"确实是两个不同的人"）。 */
    public Map<String, Long> userIdByAccount() {
        return Map.copyOf(userIdByAccount);
    }

    /** 账号对应的 userId；第一次见到就分配一个（重连后同一个账号拿到同一个）。 */
    private long userIdOf(String account) {
        return userIdByAccount.computeIfAbsent(account, ignored -> nextUserId.incrementAndGet());
    }

    public long received(String cmd) {
        AtomicLong counter = receivedByCmd.get(cmd);
        return counter == null ? 0L : counter.get();
    }

    public int connections() {
        return connections.get();
    }

    public long bytesReceived() {
        return bytesReceived.get();
    }

    /**
     * 向所有活着的连接主动推一条消息（没有对应的在途请求）。
     * <p>
     * 生产服务端大量使用主动推送（其他玩家状态、活动通知、踢下线）。压测端必须能收下并
     * 交给处理者，否则"服务器发了而客户端没处理"会被误判成服务端卡住。
     */
    public void push(String cmd, ProtobufMessage payload) {
        byte[] wire = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, cmd, codec.encode(payload));
        for (Channel channel : liveChannels) {
            channel.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(wire.clone())));
        }
    }

    /**
     * 强制断开所有连接（模拟服务端重启 / 踢人），用于验证压测端的重连逻辑。
     */
    public void disconnectAll() {
        for (Channel channel : liveChannels) {
            channel.close();
        }
    }

    @Override
    public void close() {
        serverChannel.close().syncUninterruptibly();
        bossGroup.shutdownGracefully(0, 200, java.util.concurrent.TimeUnit.MILLISECONDS).syncUninterruptibly();
        workerGroup.shutdownGracefully(0, 200, java.util.concurrent.TimeUnit.MILLISECONDS).syncUninterruptibly();
    }

    /**
     * 每个连接一个处理器实例，因此解码器可以是<b>连接私有</b>的状态机 —— 这正对应生产服务端的做法。
     */
    private final class ServerHandler extends SimpleChannelInboundHandler<WebSocketFrame> {

        private final MessageCodec.Decoder decoder = new MessageCodec.Decoder();
        /**
         * 这条连接对应的 userId；登录时按账号分配。
         * <p>
         * 是<b>连接私有</b>的状态（每个连接一个 handler 实例），所以不需要加锁：
         * 一个连接的读事件只会在它自己的 event loop 线程上跑。
         */
        private long userId;

        @Override
        public void channelActive(ChannelHandlerContext ctx) {
            connections.incrementAndGet();
            liveChannels.add(ctx.channel());
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            liveChannels.remove(ctx.channel());
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, WebSocketFrame frame) {
            if (!(frame instanceof BinaryWebSocketFrame)) {
                return;
            }
            ByteBuf content = ((BinaryWebSocketFrame) frame).content();
            byte[] bytes = new byte[content.readableBytes()];
            content.readBytes(bytes);
            bytesReceived.addAndGet(bytes.length);

            decoder.append(bytes, 0, bytes.length);
            while (true) {
                MessageCodec.Frame request = decoder.next();
                if (request == null) {
                    return;
                }
                receivedByCmd.computeIfAbsent(request.cmd(), key -> new AtomicLong()).incrementAndGet();
                respond(ctx, request);
            }
        }

        private void respond(ChannelHandlerContext ctx, MessageCodec.Frame request) {
            ProtobufMessage requestMsg;
            try {
                requestMsg = codec.decodeRequest(request.cmd(), request.payload());
            } catch (RuntimeException e) {
                // 服务端真实行为：解析不了就丢弃，不回任何东西。压测端会表现为超时。
                return;
            }
            // 登录是"这条连接是谁"的唯一来源：之后所有请求都靠它归属到某个用户。
            // 放在这里而不是让每个替身自己解析账号：账号字段只出现在登录请求里，
            // 而 80_x 的业务请求不带账号 —— 替身如果自己解析，就必须自己维护连接状态。
            if (userId == 0 && PbCodec.CMD_TEST_LOGIN.equals(request.cmd())) {
                userId = userIdOf(requestMsg.getString("account"));
            }
            ProtobufMessage responseMsg = respondWith(request.cmd(), requestMsg);
            if (responseMsg == null) {
                return;
            }
            byte[] payload = codec.encode(responseMsg);
            byte[] wire = MessageCodec.encode(MessageCodec.TYPE_EXTENSION_WITHOUT_SEQ, request.cmd(), payload);
            ctx.writeAndFlush(new BinaryWebSocketFrame(Unpooled.wrappedBuffer(wire)));
        }

        private ProtobufMessage respondWith(String cmd, ProtobufMessage requestMsg) {
            Responder contextual = contextualResponder;
            if (contextual != null) {
                return contextual.respond(new RequestContext(cmd, requestMsg, userId));
            }
            return responder.apply(cmd, requestMsg);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }
}
