package com.zyd.game.crossserver;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;
import com.zyd.game.rpc.usermail.MailDeliverCalls;
import com.zyd.game.rpc.usermail.MailDeliverCodec;
import com.zyd.game.rpc.usermail.MailDeliverReply;
import com.zyd.game.rpc.usermail.MailDeliverRequest;

/**
 * 用 {@code peer.proto} 回源游戏服的网关（通道 A / B / C 的生产实现）。
 *
 * <h2>寻址</h2>
 * {@code zoneId → GameServerEndpoint}（见 {@link GameServerEndpoints}）。找不到地址时：
 * 通道 A 回 {@link MailDelivery#unreachable}、通道 B 让 future 异常完成、通道 C 直接丢 ——
 * <b>都不抛异常</b>，因为「这台机器还没配某个区服」是部署状态，不该让玩法在业务线程上炸。
 *
 * <h2>通道之间只差三件事</h2>
 * <ul>
 *   <li>失败怎么表达：A 折成四种结论；B 让 future 异常完成；C 吞掉；</li>
 *   <li>超时：A/B 用构造时给的 {@code deadlineMs}；C 用更短的 {@code notifyDeadlineMs}；</li>
 *   <li>要不要日志：A 的 UNREACHABLE 与 B 的失败记 WARN（业务要据此重试/降级），C 只记 DEBUG。</li>
 * </ul>
 *
 * <h2>为什么每个对端只建一条连接</h2>
 * {@link PeerCallClient} 内部是 gRPC 通道（线程安全、自带连接管理），按地址缓存即可；
 * 每次调用新建会让「一台游戏服 20 个 Actor 并发回源」变成 20 次握手。
 *
 * <h2>并发</h2>
 * 缓存由 {@link ReentrantLock} 保护（仓库约定：模块内禁用 {@code synchronized}）；
 * {@link PeerCallClient} 本身线程安全，所以锁只在「取/建客户端」时持有，调用期间不持锁
 * —— 否则一次慢调用会挡住所有区服的到期重连。
 */
public final class PeerGameServerGateway implements GameServerGateway, AutoCloseable {

    /** 通道 A 不可达 / 通道 B 失败的事件名。 */
    public static final String EVENT_UNREACHABLE = "crossserver.gateway.unreachable";

    public static final String EVENT_CALL_FAILED = "crossserver.gateway.call.failed";

    public static final String EVENT_NOTIFY_DROPPED = "crossserver.gateway.notify.dropped";

    /** 通道 C 的默认超时：通知不该比业务调用等得更久。 */
    static final long DEFAULT_NOTIFY_DEADLINE_MS = 500L;

    private final GameServerEndpoints endpoints;

    private final long deadlineMs;

    private final long notifyDeadlineMs;

    private final LogSink logSink;

    private final String nodeId;

    private final ReentrantLock clientLock = new ReentrantLock();

    private final Map<String, PeerCallClient> clients = new LinkedHashMap<>();

    private boolean closed;

    public PeerGameServerGateway(GameServerEndpoints endpoints, long deadlineMs, long notifyDeadlineMs,
                                 String nodeId, LogSink logSink) {
        this.endpoints = java.util.Objects.requireNonNull(endpoints, "endpoints");
        this.logSink = java.util.Objects.requireNonNull(logSink, "logSink");
        this.nodeId = nodeId == null ? "" : nodeId;
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("deadlineMs 必须为正：" + deadlineMs);
        }
        if (notifyDeadlineMs <= 0) {
            throw new IllegalArgumentException("notifyDeadlineMs 必须为正：" + notifyDeadlineMs);
        }
        this.deadlineMs = deadlineMs;
        this.notifyDeadlineMs = notifyDeadlineMs;
    }

    public PeerGameServerGateway(GameServerEndpoints endpoints, long deadlineMs, String nodeId, LogSink logSink) {
        this(endpoints, deadlineMs, DEFAULT_NOTIFY_DEADLINE_MS, nodeId, logSink);
    }

    // ------------------------------------------------------------------ 通道 A

    @Override
    public MailDelivery deliverMail(int zoneId, MailDeliverRequest request) {
        GameServerGateway.requireZoneId(zoneId);
        java.util.Objects.requireNonNull(request, "request");
        GameServerGateway.requireCommandId(request.sourceCommandId());
        GameServerEndpoint endpoint = endpoints.of(zoneId).orElse(null);
        if (endpoint == null) {
            logUnreachable(zoneId, "没有配置该区服的回源地址", request.sourceCommandId());
            return MailDelivery.unreachable("没有配置 zoneId=" + zoneId + " 的回源地址");
        }
        byte[] payload = new MailDeliverCodec().encodeRequest(new Object[]{request});
        PeerCallReply reply;
        try {
            reply = clientFor(endpoint).call(MailDeliverCalls.OPERATION,
                    context(zoneId, request.userId(), request.sourceCommandId(), request.mailType()), payload);
        } catch (RuntimeException e) {
            // 传输故障（UNAVAILABLE / DEADLINE_EXCEEDED）：没拿到结论，不能当成已投递。
            logUnreachable(zoneId, e.getClass().getSimpleName() + " - " + e.getMessage(),
                    request.sourceCommandId());
            return MailDelivery.unreachable(e.getClass().getSimpleName() + " - " + e.getMessage());
        }
        return toDelivery(zoneId, request.sourceCommandId(), reply);
    }

    private MailDelivery toDelivery(int zoneId, String commandId, PeerCallReply reply) {
        if (!reply.ok()) {
            logSink.log(LogLevel.WARN, EVENT_CALL_FAILED, Logs.fields(
                    "nodeId", nodeId, "zoneId", zoneId, "operation", MailDeliverCalls.OPERATION,
                    "commandId", commandId, "status", reply.status().name(),
                    "reason", reply.reason(), "message", reply.message()));
            return MailDelivery.rejected(reply.status().name() + ":" + reply.reason()
                    + (reply.message().isBlank() ? "" : (" - " + reply.message())));
        }
        MailDeliverReply decoded;
        try {
            decoded = (MailDeliverReply) new MailDeliverCodec().decodeReply(reply.payload());
        } catch (RuntimeException e) {
            // 拿到 OK 但载荷解不开：两端线格式不一致。按失败处理，绝不猜成「已投递」。
            logSink.log(LogLevel.ERROR, EVENT_CALL_FAILED, Logs.fields(
                    "nodeId", nodeId, "zoneId", zoneId, "operation", MailDeliverCalls.OPERATION,
                    "commandId", commandId, "error", "解码应答失败：" + e.getMessage()));
            return MailDelivery.rejected("BAD_REPLY:" + e.getMessage());
        }
        if (decoded.delivered()) {
            return MailDelivery.delivered(decoded.mailId());
        }
        if ("DUPLICATE".equals(decoded.reason())) {
            return MailDelivery.duplicate();
        }
        return MailDelivery.rejected(decoded.reason());
    }

    // ------------------------------------------------------------------ 通道 B

    @Override
    public CompletableFuture<byte[]> callUserAction(int zoneId, long userId, String commandId, String operation,
                                                    byte[] payload) {
        GameServerGateway.requireZoneId(zoneId);
        GameServerGateway.requireCommandId(commandId);
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        if (operation == null || operation.isBlank()) {
            throw new IllegalArgumentException("operation 不能为空（对端按操作名注册处理体）");
        }
        GameServerEndpoint endpoint = endpoints.of(zoneId).orElse(null);
        if (endpoint == null) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "没有配置 zoneId=" + zoneId + " 的回源地址"));
        }
        try {
            PeerCallReply reply = clientFor(endpoint).call(operation,
                    context(zoneId, userId, commandId, operation), payload);
            if (reply.ok()) {
                return CompletableFuture.completedFuture(reply.payload());
            }
            logSink.log(LogLevel.WARN, EVENT_CALL_FAILED, Logs.fields(
                    "nodeId", nodeId, "zoneId", zoneId, "operation", operation, "commandId", commandId,
                    "status", reply.status().name(), "reason", reply.reason(), "message", reply.message()));
            return CompletableFuture.failedFuture(new PeerActionRejectedException(reply.status(), reply.reason(),
                    reply.message()));
        } catch (RuntimeException e) {
            // 「不知道结果」必须原样交出去：调用方据此决定是否降级到通道 A（而不是当成功）。
            return CompletableFuture.failedFuture(e);
        }
    }

    // ------------------------------------------------------------------ 通道 C

    @Override
    public void notify(int zoneId, String event, byte[] payload) {
        notify(zoneId, 0L, event, payload);
    }

    @Override
    public void notify(int zoneId, long userId, String event, byte[] payload) {
        if (zoneId <= 0 || event == null || event.isBlank()) {
            return;
        }
        GameServerEndpoint endpoint = endpoints.of(zoneId).orElse(null);
        if (endpoint == null) {
            logSink.log(LogLevel.DEBUG, EVENT_NOTIFY_DROPPED, Logs.fields(
                    "nodeId", nodeId, "zoneId", zoneId, "event", event, "reason", "没有配置回源地址"));
            return;
        }
        try {
            // 目标用户必须进上下文：对端按 crossserver.userId 找会话，缺了只能丢弃这条推送。
            clientFor(endpoint, notifyDeadlineMs).call(event, context(zoneId, userId, "", event), payload);
        } catch (RuntimeException e) {
            logSink.log(LogLevel.DEBUG, EVENT_NOTIFY_DROPPED, Logs.fields(
                    "nodeId", nodeId, "zoneId", zoneId, "event", event,
                    "error", e.getClass().getSimpleName() + " - " + e.getMessage()));
        }
    }

    // ------------------------------------------------------------------ 内部

    /**
     * 回源上下文。
     *
     * <p><b>为什么把 commandId 放进上下文</b>：对端可以用它做「同一条命令不重复执行」的判定，
     * 而不必依赖各自协议的字段名；同时也让对端日志能直接按 commandId 串起来。
     */
    private Map<String, String> context(int zoneId, long userId, String commandId, String kind) {
        Map<String, String> context = new LinkedHashMap<>();
        context.put("crossserver.nodeId", nodeId);
        context.put("crossserver.zoneId", Integer.toString(zoneId));
        context.put("crossserver.kind", kind == null ? "" : kind);
        context.put("crossserver.commandId", commandId == null ? "" : commandId);
        if (userId > 0) {
            context.put("crossserver.userId", Long.toString(userId));
        }
        return context;
    }

    private PeerCallClient clientFor(GameServerEndpoint endpoint) {
        return clientFor(endpoint, deadlineMs);
    }

    private PeerCallClient clientFor(GameServerEndpoint endpoint, long deadline) {
        String key = endpoint.address() + "@" + deadline;
        clientLock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("网关已关闭（nodeId=" + nodeId + "）：不再发起回源");
            }
            PeerCallClient client = clients.get(key);
            if (client == null) {
                client = PeerCallClient.connect(endpoint.host(), endpoint.port(), deadline);
                clients.put(key, client);
            }
            return client;
        } finally {
            clientLock.unlock();
        }
    }

    private void logUnreachable(int zoneId, String reason, String commandId) {
        logSink.log(LogLevel.WARN, EVENT_UNREACHABLE, Logs.fields(
                "nodeId", nodeId, "zoneId", zoneId, "commandId", commandId,
                "operation", MailDeliverCalls.OPERATION, "reason", reason));
    }

    /** 当前缓存的连接数（用例与运维自查用）。 */
    public int clientCount() {
        clientLock.lock();
        try {
            return clients.size();
        } finally {
            clientLock.unlock();
        }
    }

    @Override
    public void close() {
        java.util.List<PeerCallClient> snapshot;
        clientLock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            snapshot = java.util.List.copyOf(clients.values());
            clients.clear();
        } finally {
            clientLock.unlock();
        }
        for (PeerCallClient client : snapshot) {
            try {
                client.close();
            } catch (RuntimeException e) {
                // 关闭路径不掩盖主流程结果
            }
        }
    }

    /** 通道 B 的对端拒绝（{@link PeerStatus#REJECTED} 等），带机器可读原因码。 */
    public static final class PeerActionRejectedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final transient PeerStatus status;

        private final String reason;

        PeerActionRejectedException(PeerStatus status, String reason, String message) {
            super("对端拒绝：" + status.name() + ":" + reason + (message == null || message.isBlank()
                    ? "" : (" - " + message)));
            this.status = status;
            this.reason = reason == null ? "" : reason;
        }

        public PeerStatus status() {
            return status;
        }

        public String reason() {
            return reason;
        }
    }
}