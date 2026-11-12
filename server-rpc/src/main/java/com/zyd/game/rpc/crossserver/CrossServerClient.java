package com.zyd.game.rpc.crossserver;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;

/**
 * <b>跨服客户端（带类型的门面）</b>：把通用互调（{@link PeerCallClient}）包成「战区语义」的调用。
 *
 * <p><b>为什么还要这一层</b>：通用互调只给五种结论 + 原因码字符串。跨服的调用方要的是
 * 「版本不符 / 该服被排除 / 未注册 / 用途不符」这些<b>可枚举</b>的结论，以及「服务端用的哪个版本、
 * 路由到哪个组」。把它们从 context 与 reason 里解出来，只在这里做一次 ——
 * 否则每个调用方都要自己解析一遍，迟早有一处把原因码拼错。
 *
 * <p><b>它只做「发一条、解一条」</b>：不重试、不缓存、不判断业务语义。跨服操作可能不幂等
 * （发奖、扣资源），自动重试会让一次超时变成两次副作用。
 *
 * <p><b>「拿到了结论」与「没拿到结论」分开</b>：服务端结论走返回值；传输故障
 * （{@code UNAVAILABLE} / {@code DEADLINE_EXCEEDED}）<b>照常抛</b> {@code StatusRuntimeException}。
 *
 * <p><b>并发</b>：{@link PeerCallClient} 线程安全，本类无状态，可跨线程共享；{@link #close()} 由创建方调用。
 */
public final class CrossServerClient implements AutoCloseable {

    private final PeerCallClient peer;

    private CrossServerClient(PeerCallClient peer) {
        this.peer = peer;
    }

    /**
     * @param host       跨服进程地址
     * @param port       跨服进程 gRPC 端口
     * @param deadlineMs 单次调用超时；必须为正（不提供「无限等」）
     */
    public static CrossServerClient connect(String host, int port, long deadlineMs) {
        return new CrossServerClient(PeerCallClient.connect(host, port, deadlineMs));
    }

    /** 发一次不带负载的调用（诊断操作常用）。 */
    public Reply call(String purpose, long snapshotVersion, int zoneId, String operation) {
        return call(purpose, snapshotVersion, zoneId, operation, new byte[0]);
    }

    /**
     * 发一次跨服调用。
     *
     * @param purpose         用途（必须与服务端一致）
     * @param snapshotVersion 调用方钉的版本；{@code 0} = 不校验（只用于诊断）
     * @param zoneId          发起方的服
     * @param operation       操作名（服务端注册表的键）
     * @param payload         负载；{@code null} 视为空
     * @return 服务端的结论
     * @throws io.grpc.StatusRuntimeException 传输故障（没拿到结论）
     */
    public Reply call(String purpose, long snapshotVersion, int zoneId, String operation, byte[] payload) {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(operation, "operation");
        Map<String, String> context = new LinkedHashMap<>();
        context.put(WarZoneCrossServerRouter.CONTEXT_PURPOSE, purpose);
        context.put(WarZoneCrossServerRouter.CONTEXT_SNAPSHOT_VERSION, Long.toString(snapshotVersion));
        context.put(WarZoneCrossServerRouter.CONTEXT_ZONE_ID, Integer.toString(zoneId));
        PeerCallReply reply = peer.call(operation, context, payload);
        return new Reply(toStatus(reply), parseLong(reply.context(WarZoneCrossServerRouter.CONTEXT_SNAPSHOT_VERSION)),
                parseInt(reply.context("group_index")), reply.payload(), reply.message());
    }

    /**
     * 把通用结论映射成跨服语义。
     *
     * <p><b>未知原因码一律归成 {@code FAILED}</b>：新加的原因码在旧客户端上会落进这一档 ——
     * 它会显示消息、不会静默当成成功。反过来（未知原因当 OK）会让调用方拿一个空负载去结算。
     */
    private static Status toStatus(PeerCallReply reply) {
        return switch (reply.status()) {
            case OK -> Status.OK;
            case UNSUPPORTED -> Status.UNSUPPORTED;
            case INVALID_ARGUMENT -> Status.INVALID_ARGUMENT;
            case FAILED -> Status.FAILED;
            case REJECTED -> switch (reply.reason()) {
                case WarZoneCrossServerRouter.REASON_VERSION_MISMATCH -> Status.VERSION_MISMATCH;
                case WarZoneCrossServerRouter.REASON_NO_ROUTE -> Status.NO_ROUTE;
                // 路由层也会用 INVALID_ARGUMENT 拒绝（缺 purpose / zone_id、用途不符）：它是一条
                // 明确的结论（改配置或改请求），不能落到 FAILED 那一档去「查日志」。
                case WarZoneCrossServerRouter.REASON_INVALID_ARGUMENT -> Status.INVALID_ARGUMENT;
                default -> Status.FAILED;
            };
        };
    }

    private static long parseLong(String text) {
        if (text == null || text.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static int parseInt(String text) {
        if (text == null || text.isBlank()) {
            return -1;
        }
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * <b>底层通用互调客户端</b>：给契约层用
     * （{@code PeerRemotes.remote(契约, client.peer(), codecs, context)}）。
     *
     * <p><b>它绕过战区的版本校验</b>：版本要由契约自己带（放进方法参数或 context）——
     * 拿它发战区语义的调用就没有 {@code VERSION_MISMATCH} 这道拦截了。
     * 业务代码请优先走 {@link #call}；只有用接口定义的新契约才用这个。
     */
    public com.zyd.game.rpc.peer.PeerCallClient peer() {
        return peer;
    }

    @Override
    public void close() {
        peer.close();
    }

    /** 跨服语义的结论（与 {@code WarZoneCrossServerRouter} 的原因码一一对应）。 */
    public enum Status {
        OK,
        VERSION_MISMATCH,
        NO_ROUTE,
        UNSUPPORTED,
        INVALID_ARGUMENT,
        FAILED
    }

    /**
     * 一次调用的结论。
     *
     * @param status          结论
     * @param snapshotVersion 服务端实际使用的版本（{@code VERSION_MISMATCH} 时是它的钉死版本）
     * @param groupIndex      路由到的战区组；{@code -1} = 没有路由
     * @param payload         处理器返回的负载（非 {@code OK} 时为空数组）
     * @param message         人可读说明（失败时必填）
     */
    public record Reply(Status status, long snapshotVersion, int groupIndex, byte[] payload, String message) {

        public boolean ok() {
            return status == Status.OK;
        }
    }
}
