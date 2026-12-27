package com.zyd.game.gameserver.module.match;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.gameserver.compat.PbResponseSender;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGateway;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.misc.room.core.RoomCommands;
import com.zyd.game.rpc.match.MatchFoundNotice;
import com.zyd.game.rpc.match.MatchResultRoute;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.match.RoomCreateCodec;
import com.zyd.game.rpc.match.RoomCreateReply;
import com.zyd.game.rpc.match.RoomCreateRequest;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;
import com.zyd.game.rpc.ticket.RoomTicketStore;

/**
 * <b>游戏服侧的匹配结果闭环</b>：把跨服 {@code match.found} 变成「建房 + 记绑定 + 推 {@code 2_103}」。
 *
 * <h2>为什么由每个成员的游戏服各自建房</h2>
 * 匹配单元与房间分别在跨服的两个 purpose（{@code match} / {@code room}，可各自承载 / 升级）。
 * 匹配结果经通道 C 送达每个成员的游戏服后，各游戏服以同一个 {@code matchId} 幂等调用
 * {@code room.create}：第一次真正建房并分配房号，其余两次拿回同一个房号（不会多建桌）。
 *
 * <h2>写什么、推什么</h2>
 * <ul>
 *   <li>建房成功后把 {@code userId → (roomId, roomType, route, leaseEpoch, ticketNonce)} 记进绑定表
 *       （{@link Binding}）：后续 {@code 2_1} 进房带 {@code leaseEpoch} 做切主校验；</li>
 *   <li>配置了房间票据 Redis 时给在线成员签发一次性票据（A5-L），nonce 记进绑定表但<b>暂不下发</b>
 *       {@code 2_103}（客户端/网关暂不使用；路径 A 不消费票据）。出票失败只记日志，不影响路径 A；</li>
 *   <li>给在线玩家推 {@code 2_103 MatchResultNotify}：{@code roomId / roomType / linkMode / route / userIds}。
 *       离线则不推（{@code 2_103} 不缓存；重连后客户端可重新进房）；</li>
 *   <li>等待 / 取消回执用 {@code 2_104 MatchAckNotify}（由 {@code MatchCommandListeners} 调 {@link #pushMatchAck}）。</li>
 * </ul>
 *
 * <p><b>并发</b>：绑定表是 {@link ConcurrentHashMap}；网关调用是线程安全的。本类无其它可变状态。
 */
public final class MatchFlowService {

    /** 匹配结果通知的协议消息全限定名（proto 包名属房间协议面）。 */
    private static final String MATCH_RESULT_NOTIFY_MSG =
            "com.zyd.game.gameserver.module.room.MatchResultNotify";

    /** 匹配回执通知的协议消息全限定名（proto 包名属房间协议面）。 */
    private static final String MATCH_ACK_NOTIFY_MSG =
            "com.zyd.game.gameserver.module.room.MatchAckNotify";

    /** 房间票据默认有效期（秒）：覆盖「匹配结果下发 → 玩家进房」的常见间隔。 */
    public static final int DEFAULT_TICKET_TTL_SECONDS = 120;

    /**
     * 绑定表里的一条记录：玩家当前所在的跨服房间。
     *
     * @param ticketNonce 最近一次签发的房间票据 nonce（未出票 / 出票失败为空串；暂不下发客户端）
     */
    public record Binding(String roomId, String roomType, String route, long leaseEpoch, String ticketNonce) {
    }

    /** 路由信息（从网关路由表摘出来的不可变快照）。 */
    public record RouteInfo(String purpose, long snapshotVersion, int groupIndex, String ownerNodeId,
                            long ownerEpoch) {
    }

    /** 匹配闭环只需要网关的两件事：发一次跨服调用、查当前路由。 */
    public interface Gateway {

        PeerCallReply call(String purpose, int zoneId, String operation, byte[] payload);

        Optional<RouteInfo> route(String purpose, int zoneId);
    }

    /** 把生产网关适配成 {@link Gateway}（{@code null} 原样返回）。 */
    public static Gateway adapt(CrossServerRouterGateway gateway) {
        if (gateway == null) {
            return null;
        }
        return new Gateway() {
            @Override
            public PeerCallReply call(String purpose, int zoneId, String operation, byte[] payload) {
                return gateway.call(purpose, zoneId, operation, payload);
            }

            @Override
            public Optional<RouteInfo> route(String purpose, int zoneId) {
                return gateway.route(purpose, zoneId)
                        .map(r -> new RouteInfo(r.purpose(), r.snapshotVersion(), r.groupIndex(),
                                r.ownerNodeId(), r.ownerEpoch()));
            }
        };
    }

    private final Supplier<Gateway> gatewaySupplier;

    private final Function<Long, User> onlineUsers;

    private final PbResponseSender sender;

    private final LogSink logSink;

    /** 房间票据存储（{@code null} = 未配置票据 Redis，不签票；路径 A 不受影响）。 */
    private final RoomTicketStore ticketStore;

    private final int ticketTtlSeconds;

    private final Map<Long, Binding> bindings = new ConcurrentHashMap<>();

    /**
     * @param gatewaySupplier 跨服网关（启动后才有；懒取，允许装配早于网关）
     * @param onlineUsers     在线用户查询（离线返回 {@code null}）
     * @param sender          会话推送出口
     * @param logSink         结构化日志出口
     */
    public MatchFlowService(Supplier<Gateway> gatewaySupplier, Function<Long, User> onlineUsers,
                            PbResponseSender sender, LogSink logSink) {
        this(gatewaySupplier, onlineUsers, sender, logSink, null, DEFAULT_TICKET_TTL_SECONDS);
    }

    /**
     * @param gatewaySupplier  跨服网关（懒取）
     * @param onlineUsers      在线用户查询
     * @param sender           会话推送出口
     * @param logSink          结构化日志出口
     * @param ticketStore      房间票据存储；{@code null} = 不签票
     * @param ticketTtlSeconds 票据有效期（秒，必须为正）
     */
    public MatchFlowService(Supplier<Gateway> gatewaySupplier, Function<Long, User> onlineUsers,
                            PbResponseSender sender, LogSink logSink, RoomTicketStore ticketStore,
                            int ticketTtlSeconds) {
        if (ticketTtlSeconds <= 0) {
            throw new IllegalArgumentException("票据 TTL 必须为正（秒）：" + ticketTtlSeconds);
        }
        this.gatewaySupplier = gatewaySupplier;
        this.onlineUsers = onlineUsers;
        this.sender = sender;
        this.logSink = logSink;
        this.ticketStore = ticketStore;
        this.ticketTtlSeconds = ticketTtlSeconds;
    }

    /** 绑定记录（未匹配 / 未建房返回空）。 */
    public Optional<Binding> bindingOf(long userId) {
        return Optional.ofNullable(bindings.get(userId));
    }

    /** 清除绑定（离开房间 / 重进本地房时调）。 */
    public void clearBinding(long userId) {
        bindings.remove(userId);
    }

    /**
     * 处理一条 {@code match.found}：以 {@code matchId} 幂等建房，记绑定，给该用户推 {@code 2_103}。
     *
     * @param notice 跨服匹配单元的桌结果
     * @param userId 本次通知的目标玩家（调用上下文 {@code crossserver.userId}）
     */
    public void onMatchFound(MatchFoundNotice notice, long userId) {
        MatchFoundNotice.Member self = notice.members().stream()
                .filter(member -> member.userId() == userId)
                .findFirst().orElse(null);
        if (self == null) {
            logSink.log(LogLevel.WARN, "match.found.ignored", Logs.fields(
                    "matchId", notice.matchId(), "userId", userId, "reason", "通知里没有这个玩家"));
            return;
        }
        Gateway gateway = gatewaySupplier.get();
        if (gateway == null) {
            logSink.log(LogLevel.WARN, "match.found.dropped", Logs.fields(
                    "matchId", notice.matchId(), "userId", userId, "reason", "跨服网关未启用"));
            return;
        }
        long ownerUserId = notice.members().isEmpty() ? userId : notice.members().get(0).userId();
        byte[] request = new RoomCreateCodec().encodeRequest(new Object[] {new RoomCreateRequest(
                "room:create:" + notice.matchId(), notice.matchId(), notice.roomType(), ownerUserId)});
        PeerCallReply reply = gateway.call(RoomCalls.PURPOSE, self.zoneId(), RoomCalls.OPERATION_CREATE, request);
        if (reply.status() != PeerStatus.OK) {
            logSink.log(LogLevel.WARN, "match.found.create_failed", Logs.fields(
                    "matchId", notice.matchId(), "userId", userId, "zoneId", self.zoneId(),
                    "status", reply.status(), "reason", reply.reason()));
            return;
        }
        RoomCreateReply created;
        try {
            created = (RoomCreateReply) new RoomCreateCodec().decodeReply(reply.payload());
        } catch (RuntimeException e) {
            logSink.log(LogLevel.WARN, "match.found.create_failed", Logs.fields(
                    "matchId", notice.matchId(), "userId", userId, "error", "解码建房应答失败：" + e.getMessage()));
            return;
        }
        if (created.roomId() == null || created.roomId().isBlank()) {
            logSink.log(LogLevel.WARN, "match.found.create_failed", Logs.fields(
                    "matchId", notice.matchId(), "userId", userId, "reason", created.reason()));
            return;
        }
        Optional<RouteInfo> route = gateway.route(RoomCalls.PURPOSE, self.zoneId());
        String routeText = route.map(r -> new MatchResultRoute(r.purpose(), r.snapshotVersion(), r.groupIndex(),
                r.ownerNodeId(), r.ownerEpoch()).format()).orElse("");
        long leaseEpoch = route.map(RouteInfo::ownerEpoch).orElse(0L);
        User user = onlineUsers.apply(userId);
        // A5-L：给在线玩家签一张一次性票据（绑定 userId/roomId/leaseEpoch）。暂不下发 2_103；
        // 出票失败（Redis 不可达等）只记日志，不阻塞路径 A（2_103 与 2_1 进房照常）。
        String ticketNonce = "";
        if (user != null && ticketStore != null) {
            try {
                ticketNonce = ticketStore.issue(userId, created.roomId(), leaseEpoch, ticketTtlSeconds, "")
                        .ticket().nonce();
            } catch (RuntimeException e) {
                logSink.log(LogLevel.WARN, "match.ticket.issue_failed", Logs.fields(
                        "matchId", notice.matchId(), "userId", userId, "roomId", created.roomId(),
                        "error", String.valueOf(e.getMessage())));
            }
        }
        bindings.put(userId, new Binding(created.roomId(), notice.roomType(), routeText, leaseEpoch, ticketNonce));

        List<Long> userIds = notice.members().stream().map(MatchFoundNotice.Member::userId).toList();
        Message message = ProtobufMessage.create(MATCH_RESULT_NOTIFY_MSG)
                .putString("roomId", created.roomId())
                .putString("roomType", notice.roomType())
                .putString("linkMode", notice.linkMode())
                .putString("route", routeText)
                .putList("userIds", userIds);
        if (user != null) {
            sender.send(RoomCommands.MATCH_RESULT, message, user);
        }
    }

    /** 推 {@code 2_104} 匹配回执（等待中 / 已取消）；玩家离线直接丢。 */
    public void pushMatchAck(long userId, String roomType, String status, int position) {
        User user = onlineUsers.apply(userId);
        if (user == null) {
            return;
        }
        Message message = ProtobufMessage.create(MATCH_ACK_NOTIFY_MSG)
                .putString("roomType", roomType == null ? "" : roomType)
                .putString("status", status)
                .putInt("position", position);
        sender.send(RoomCommands.MATCH_ACK, message, user);
    }

    /** 绑定表大小（用例断言用）。 */
    int bindingCount() {
        return bindings.size();
    }
}
