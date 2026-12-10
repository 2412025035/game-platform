package com.zyd.game.rpc.crossserver;

import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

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
        return send(operation, context, payload);
    }

    /**
     * 按「组」调用（分片宿主必须用这一条）。
     *
     * <p><b>为什么必须显式给 {@code groupIndex}</b>：{@code zoneId} 到组的映射属于<b>调用方</b>
     * （它在本地路由表里已经算过），宿主只校验「这一组此刻是不是归我」。
     * 不带 {@code group_index} 时宿主会以 {@code INVALID_ARGUMENT} 拒绝
     * （「缺少 context「group_index」」）—— 2026-12-10 端到端用例实测踩到：
     * 只用 zoneId 的旧重载对分片宿主根本不可用。
     *
     * @param purpose        用途
     * @param snapshotVersion 战区版本（宿主固定版本，不符回 {@code VERSION_MISMATCH}）
     * @param groupIndex     逻辑战区组号（调用方按本地路由表算出来的）
     * @param zoneId         请求涉及的区服（宿主用它做日志与业务判定）
     * @param operation      操作名
     * @param payload        负载；{@code null} 视为空
     * @return 服务端的结论
     */
    public Reply call(String purpose, long snapshotVersion, int groupIndex, int zoneId, String operation,
                      byte[] payload) {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(operation, "operation");
        Map<String, String> context = new LinkedHashMap<>();
        context.put(WarZoneCrossServerRouter.CONTEXT_PURPOSE, purpose);
        context.put(WarZoneCrossServerRouter.CONTEXT_SNAPSHOT_VERSION, Long.toString(snapshotVersion));
        context.put(WarZoneCrossServerRouter.CONTEXT_ZONE_ID, Integer.toString(zoneId));
        // 键名与宿主（crossserver 模块）的 CONTEXT_GROUP_INDEX 一致；本模块是它的上游，不能反向 import。
        context.put("group_index", Integer.toString(groupIndex));
        return send(operation, context, payload);
    }

    private Reply send(String operation, Map<String, String> context, byte[] payload) {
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
            case REJECTED -> rejectedStatus(reply.reason());
        };
    }

    /**
     * 拒绝原因码 → 跨服语义。
     *
     * <p>两个路由层的码表都要认：{@code WarZoneCrossServerRouter}（通用路由）与分片宿主
     * （{@code NOT_OWNER} / {@code MIGRATING} / {@code NOT_READY} / {@code EPOCH_MISMATCH}）。
     * 后者的常量在 {@code crossserver} 模块（本模块的<b>下游</b>），反向 import 会形成模块环，
     * 所以这里写字面量 —— 字符串是线上契约，改动要两端同时上线。
     *
     * <p>都不认的原因码落到 {@code FAILED}：它会显示消息、不会静默当成成功；
     * 反过来（未知原因当 OK）会让调用方拿一个空负载去结算。
     */
    private static Status rejectedStatus(String reason) {
        return switch (reason) {
            case WarZoneCrossServerRouter.REASON_VERSION_MISMATCH -> Status.VERSION_MISMATCH;
            case WarZoneCrossServerRouter.REASON_NO_ROUTE -> Status.NO_ROUTE;
            // 路由层也会用 INVALID_ARGUMENT 拒绝（缺 purpose / zone_id、用途不符）：它是一条
            // 明确的结论（改配置或改请求），不能落到 FAILED 那一档去「查日志」。
            case WarZoneCrossServerRouter.REASON_INVALID_ARGUMENT -> Status.INVALID_ARGUMENT;
            // 分片宿主的拒绝码：都表示「这台不是该找的那台（或还没准备好）」，
            // 调用方的动作是刷新路由后重试，与 NO_ROUTE 同一种处理。不映射会落进 FAILED ——
            // 那看起来像对端崩了，而实际是「你打错了节点」（2026-12-10 端到端用例实测踩到）。
            case "NOT_OWNER", "MIGRATING", "NOT_READY", "EPOCH_MISMATCH" -> Status.NO_ROUTE;
            default -> Status.FAILED;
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
     * @param snapshotVersion 服务端实际使用的版本（{@code VERSION_MISMATCH} 时是它的固定版本）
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
