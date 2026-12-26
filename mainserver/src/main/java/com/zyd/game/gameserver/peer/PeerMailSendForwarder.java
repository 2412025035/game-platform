package com.zyd.game.gameserver.peer;

import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;
import com.zyd.game.rpc.usermail.MailSendCalls;
import com.zyd.game.rpc.usermail.MailSendCodec;
import com.zyd.game.rpc.usermail.MailSendReply;
import com.zyd.game.rpc.usermail.MailSendRequest;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * <b>{@code user.mail.send} 的跨节点转发</b>：GM 只连一个固定入口，收件人却可能落在别的进程。
 *
 * <h2>为什么必须转发</h2>
 * 玩家资产按 {@code userId} 的区号前缀落 {@code user_z<originZoneId>}，而每个进程的
 * {@link com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot} 只装<b>本机</b>承载的区服
 * （{@code UserDbRouteTable} 也只有本机单元的区号）。所以入口进程碰上别的节点的玩家时，
 * {@code ZoneUserShardRouter} 查不到库别名 —— 这不是可以靠重试解决的，只能把同一封邮件
 * 转给真正承载该玩家的节点。
 *
 * <h2>判定顺序</h2>
 * <ol>
 *   <li><b>本机可路由就本地投递</b>（{@code localOwner}）：本机 {@code UserDbRouteTable} 有该区号
 *       的库别名即归本机。这一步保证单机 / 没配节点 id / 没加载节点目录时行为与之前完全一致；</li>
 *   <li>否则按 {@link UserCallRouter}（生产是 {@code ZoneUserCallRouter}）解析归属节点，
 *       把<b>原样的</b> {@link MailSendRequest} 经 {@code user.mail.send} 发过去；</li>
 *   <li>解析失败（{@code NoRouteException}）→ 返回 {@code REJECTED}（配置问题，重发不会变好）；</li>
 *   <li>转发传输失败 / 对端 {@code FAILED} → <b>抛异常</b>，由互调框架折成 {@code FAILED}，
 *       GM 记为 {@code UNKNOWN} 并按原 {@code requestKey} 重试 —— 重试靠
 *       {@code sourceCommandId} 判重，不会重复插信。</li>
 * </ol>
 *
 * <h2>为什么不会形成转发环</h2>
 * 收到转发的节点上，该玩家的区号在它自己的 {@code UserDbRouteTable} 里，{@code localOwner}
 * 恒为真，第一步就本地投递，不再查路由。路由指向本机时 {@link UserCallRouter#candidates}
 * 也会返回空列表，同样落到本地投递。
 *
 * <p><b>并发</b>：不可变（只持注入的三个环节），可跨线程共享。
 */
public final class PeerMailSendForwarder implements PeerMailSendOperation.Forwarder {

    private final Predicate<Long> localOwner;
    private final UserCallRouter router;
    private final PeerSender sender;

    /**
     * @param localOwner 该玩家的资产库是否归本进程（本机路由表能查到库别名）
     * @param router     跨进程路由（生产：{@code ZoneUserCallRouter}，候选为空=本机）
     * @param sender     真正把请求发到对端的出口
     */
    public PeerMailSendForwarder(Predicate<Long> localOwner, UserCallRouter router, PeerSender sender) {
        this.localOwner = Objects.requireNonNull(localOwner, "localOwner 不能为 null");
        this.router = Objects.requireNonNull(router, "router 不能为 null");
        this.sender = Objects.requireNonNull(sender, "sender 不能为 null");
    }

    /**
     * 生产出口：每次新建 gRPC 客户端、用完关闭（与 {@code UserCallDispatcher.grpcCaller} 同一取舍）。
     *
     * <p><b>状态映射</b>：{@code OK} 解出 {@link MailSendReply}；{@code FAILED} 抛异常（结果未知，
     * 请求可能已经执行）；{@code REJECTED} / {@code UNSUPPORTED} / {@code INVALID_ARGUMENT}
     * 发生在业务之前（确定未执行），折成 {@code REJECTED} 应答，让 GM 看到原因且不重试。
     */
    public static PeerSender grpcSender(UserCallConfig config) {
        UserCallConfig effective = config == null ? UserCallConfig.defaults() : config;
        MailSendCodec codec = new MailSendCodec();
        return (peer, request) -> {
            int colon = peer.lastIndexOf(':');
            if (colon <= 0 || colon == peer.length() - 1) {
                throw new IllegalArgumentException("对端不是 host:port 形式：" + peer);
            }
            String host = peer.substring(0, colon);
            int port = Integer.parseInt(peer.substring(colon + 1));
            Map<String, String> context = effective.tokenRequired()
                    ? Map.of("token", effective.token()) : Map.of();
            byte[] payload = codec.encodeRequest(new Object[]{request});
            try (PeerCallClient client = PeerCallClient.connect(host, port, effective.deadlineMs())) {
                PeerCallReply reply = client.call(MailSendCalls.OPERATION, context, payload);
                if (reply.status() == PeerStatus.FAILED) {
                    throw new IllegalStateException("收件人所属节点执行邮件投递失败：" + reply.message());
                }
                if (!reply.ok()) {
                    return MailSendReply.rejected("PEER_REJECTED",
                            reply.status() + " " + reply.reason() + " " + reply.message());
                }
                return (MailSendReply) codec.decodeReply(reply.payload());
            }
        };
    }

    @Override
    public Optional<MailSendReply> forward(MailSendRequest request) {
        Objects.requireNonNull(request, "request 不能为 null");
        long userId = request.userId();
        if (localOwner.test(userId)) {
            return Optional.empty();
        }
        List<String> candidates;
        try {
            candidates = router.candidates(userId);
        } catch (UserCallRouter.NoRouteException e) {
            // 与踢人同一处置：配置问题要明确报出来，不能落到本地投递再抛一个看不懂的库别名错误。
            return Optional.of(MailSendReply.rejected(e.reason(), e.getMessage()));
        }
        if (candidates.isEmpty()) {
            // 路由规则把目标指向本机（或只问本地）：交给本地投递；若本地也查不到库别名，
            // 会由 ShardedMailboxStore 抛出带 userId 的明确异常，而不是在这里静默丢弃。
            return Optional.empty();
        }
        Exception lastFailure = null;
        for (String peer : candidates) {
            try {
                MailSendReply reply = sender.send(peer, request);
                if (reply == null) {
                    throw new IllegalStateException("对端 " + peer + " 没有返回邮件投递应答");
                }
                return Optional.of(reply);
            } catch (Exception e) {
                lastFailure = e;
            }
        }
        throw new IllegalStateException("转发邮件到收件人所属节点失败（结果未知，请按原 requestKey 重试）："
                + (lastFailure == null ? "没有候选对端" : lastFailure.getMessage()), lastFailure);
    }

    /**
     * 发到远端节点的出口；抛异常 = 没拿到应答（结果未知）。
     */
    @FunctionalInterface
    public interface PeerSender {

        MailSendReply send(String peer, MailSendRequest request) throws Exception;
    }
}
