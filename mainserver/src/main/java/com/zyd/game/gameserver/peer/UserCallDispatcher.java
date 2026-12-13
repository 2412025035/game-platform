package com.zyd.game.gameserver.peer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.usercall.KickOutCodec;
import com.zyd.game.rpc.usercall.KickOutReply;
import com.zyd.game.rpc.usercall.KickOutRequest;

/**
 * <b>按用户投递的出口</b>：本地先试，问不到再按 {@link UserCallRouter} 的候选逐个问对端。
 *
 * <h2>为什么本地优先</h2>
 * 绝大多数请求的目标就在本进程（GM 敲的那台服）。先问本地省一次网络往返，也避免了
 * 「本服有这个人、却因为对端先回 OK 而把本服的他留着」这种分叉。
 *
 * <h2>为什么「第一个回 OK 的就是目标」</h2>
 * 按用户投递不维护用户位置表（那是旧 userjob 的机器位置表，已删除）。所以只能问：
 * 在的服会回 {@code OK}，不在的服回 {@code USER_OFFLINE}。第一个 OK 之后不必再问 ——
 * 但<b>已经问过的对端不会撤回</b>，所以同一 {@code requestId} 的重试靠接收方去重兜底。
 *
 * <h2>结论怎么读</h2>
 * <ul>
 *   <li>{@code kicked=true} —— 本地或某一台对端真的踢了（{@code detail} 里写清是哪一台）；</li>
 *   <li>{@code kicked=false, reason=USER_OFFLINE} —— 所有候选都明确回「不在我这」；</li>
 *   <li>{@code kicked=false, reason=NO_ROUTE} —— <b>路由解析失败</b>（知道用户在哪但没有该区的对端，
 *       或完全不知道位置且没有候选）。这是配置问题，重发不会变好；</li>
 *   <li>{@code kicked=false, reason=FAILED} —— 至少一台没给出结论（超时 / 拒绝 / 异常 /
 *       对方仍在执行），<b>不能当成「不在线」</b>：那种情况下重发是安全的（去重挡重复执行）。</li>
 * </ul>
 *
 * <p><b>为什么 {@code DUPLICATE} 不再等于成功</b>：接收方去重表现在记的是<b>结论</b>，
 * 已完成的重试会原样重放 {@code OK} / {@code USER_OFFLINE}；{@code DUPLICATE} 只剩
 * 「对方还在执行、还没定案」这一种含义。把它当成功，会把「第一次其实没踢成」的重试
 * 报成踢成功。所以它进失败明细，让调用方稍后核实或重发。
 *
 * <h2>并发</h2>
 * 无状态（只持注入的实现），可跨线程共享。单次投递<b>顺序</b>问各台：对端数量是「几台到几十台」
 * 这个量级，并发带来的结果聚合复杂度不划算。
 */
public final class UserCallDispatcher {

    /** 本地踢人（生产实现：{@code UserService.instance::kickOutUser4Amdin}）。 */
    public interface LocalTarget {

        /** @return {@code true} = 这个用户此刻在本进程且已被踢 */
        boolean kickOut(long userId, String prompt);
    }

    /** 调一台对端。<b>失败要抛</b>（与 {@code ReloadBroadcast.PeerCaller} 同一口径）。 */
    public interface PeerCaller {

        KickOutReply call(String peer, KickOutRequest request) throws Exception;
    }

    /** 一次投递的结论。 */
    public record Outcome(boolean kicked, String reason, String detail) {

        /** 成功原因 / 失败原因（机器可读）。 */
        public static final String OK = KickOutReply.OK;

        public static final String USER_OFFLINE = KickOutReply.USER_OFFLINE;

        public static final String FAILED = "FAILED";

        /** 路由解析失败（配置问题，重发不会变好）。 */
        public static final String NO_ROUTE = "NO_ROUTE";

        public static Outcome localOk() {
            return new Outcome(true, OK, "local");
        }

        public static Outcome peerOk(String peer) {
            return new Outcome(true, OK, peer);
        }

        public static Outcome userOffline() {
            return new Outcome(false, USER_OFFLINE, "所有候选都回 USER_OFFLINE");
        }

        public static Outcome failed(String detail) {
            return new Outcome(false, FAILED, detail);
        }

        /** 路由解析失败：明细里带具体原因码（{@code NO_ROUTE} / {@code UNKNOWN_LOCATION}）。 */
        public static Outcome noRoute(String detail) {
            return new Outcome(false, NO_ROUTE, detail);
        }

        /** 一行摘要（GM 应答用）。 */
        public String summary() {
            return "kicked=" + kicked + " reason=" + reason + " detail=" + detail;
        }
    }

    private final LocalTarget local;

    private final UserCallRouter router;

    private final PeerCaller caller;

    public UserCallDispatcher(LocalTarget local, UserCallRouter router, PeerCaller caller) {
        this.local = local;
        this.router = router;
        this.caller = caller;
    }

    /**
     * 把一次踢人送到目标进程。
     *
     * @param requestId 幂等键（重试必须复用；接收方按它去重）
     */
    public Outcome kickOut(long userId, String prompt, String requestId) {
        StringBuilder failures = new StringBuilder();
        boolean allRepliedOffline = true;
        try {
            if (local.kickOut(userId, prompt)) {
                return Outcome.localOk();
            }
        } catch (RuntimeException e) {
            // 例如离线撤销时 Redis 故障：不能当成“不在线”，也不能中断整批 GM 命令。
            // 继续询问候选节点；只有其它节点给出确定成功结论时才算完成。
            allRepliedOffline = false;
            failures.append("\n  local FAIL ").append(e.getClass().getSimpleName())
                    .append(": ").append(e.getMessage());
            MainLogger.defaultLog.warn("<UserCallDispatcher> user.call.kickOut requestId={} 本地执行失败，"
                    + "继续询问候选对端：userId={} error={}", requestId, userId, e.toString());
        }
        KickOutRequest request = new KickOutRequest(userId, prompt, requestId);
        List<String> candidates;
        try {
            candidates = router.candidates(userId);
        } catch (UserCallRouter.NoRouteException e) {
            // 配置问题不是「没拿到结论」：重发只会得到同一个答案，GM 要据此补库（NodeId / nodeconfig）。
            MainLogger.defaultLog.warn("<UserCallDispatcher> user.call.kickOut requestId={} 路由解析失败"
                    + "（重发不会变好，先修配置）：userId={} reason={} message={}",
                    requestId, userId, e.reason(), e.getMessage());
            if (!allRepliedOffline) {
                return Outcome.failed("本地执行失败且没有可用路由：" + failures
                        + "\n  route=" + e.reason() + "：" + e.getMessage());
            }
            return Outcome.noRoute(e.reason() + "：" + e.getMessage());
        }
        for (String peer : candidates) {
            try {
                KickOutReply reply = caller.call(peer, request);
                if (reply.kicked()) {
                    // 成功（含「第一次已成功、应答丢失」的重试：去重表重放的是 OK，不是 DUPLICATE）。
                    MainLogger.defaultLog.info("<UserCallDispatcher> user.call.kickOut requestId={} 由对端完成："
                            + "peer={} userId={} reply={}", requestId, peer, userId, reply.reason());
                    return Outcome.peerOk(peer);
                }
                if (!KickOutReply.USER_OFFLINE.equals(reply.reason())) {
                    // 其余结论（DUPLICATE=对方仍在执行 / EXECUTION_FAILED / 自定义拒绝）都不是「不在线」：
                    // 结果未知或失败，既不能报成功，也不能算「把所有候选都问过了」。
                    allRepliedOffline = false;
                    failures.append('\n').append("  peer ").append(peer).append(" reply=").append(reply.reason());
                }
            } catch (Exception e) {
                // 没拿到结论：不能当成「不在线」——重发是安全的（去重挡重复执行）。
                allRepliedOffline = false;
                failures.append('\n').append("  peer ").append(peer).append(" FAIL ").append(e.getMessage());
            }
        }
        if (allRepliedOffline) {
            return Outcome.userOffline();
        }
        return Outcome.failed("没有候选给出确定结论（重发安全，去重会挡重复执行）：" + failures);
    }

    /** 只做本地投递（没配对端 / 单服部署）：{@code candidates} 恒为空。 */
    public static UserCallRouter localOnly() {
        return userId -> List.of();
    }

    /**
     * 单服 / 未配置对端时的完整投递器：候选恒为空，调用器永远不会被调到。
     *
     * <p><b>为什么返回投递器而不是让 GM 走另一条直调路径</b>：显式 user id 在任何部署下都该走
     * 同一套「本地优先」语义；两条路径会让「先问本地」的含义在有无配置时不一致。
     */
    public static UserCallDispatcher localOnly(LocalTarget local) {
        return new UserCallDispatcher(local, localOnly(), (peer, request) -> {
            throw new IllegalStateException("没有配置候选对端，不应该走到这里：" + peer);
        });
    }

    /**
     * 生产用的对端调用器：每次新建 gRPC 客户端、用完关闭（与 {@code ReloadBroadcast.grpcCaller}
     * 同一取舍：调用频率低，复用连接要回答「谁负责重连」，换来的收益是零）。
     *
     * <p><b>状态映射</b>：对端回 {@code OK/REJECTED/...} 时，业务结论在载荷里（{@code KickOutReply}）；
     * 只有传输故障与「对端拒绝」才抛异常。{@code REJECTED} 常见于口令不对 —— 那说明<b>命令没执行</b>，
     * 必须让调用方看到，而不是折成「不在线」。
     *
     * @param config 提供候选超时与可选口令
     */
    public static PeerCaller grpcCaller(UserCallConfig config) {
        KickOutCodec codec = new KickOutCodec();
        return (peer, request) -> {
            int colon = peer.lastIndexOf(':');
            if (colon <= 0 || colon == peer.length() - 1) {
                throw new IllegalArgumentException("对端不是 host:port 形式：" + peer);
            }
            String host = peer.substring(0, colon);
            int port = Integer.parseInt(peer.substring(colon + 1));
            Map<String, String> context = new LinkedHashMap<String, String>();
            if (config.tokenRequired()) {
                context.put("token", config.token());
            }
            try (PeerCallClient client = PeerCallClient.connect(host, port, config.deadlineMs())) {
                PeerCallReply reply = client.call(PeerKickOutOperation.OPERATION, context,
                        codec.encodeRequest(new Object[] {request}));
                if (!reply.ok()) {
                    throw new IllegalStateException("status=" + reply.status()
                            + (reply.reason().isEmpty() ? "" : " reason=" + reply.reason())
                            + (reply.message().isEmpty() ? "" : " message=" + reply.message()));
                }
                return (KickOutReply) codec.decodeReply(reply.payload());
            } catch (io.grpc.StatusRuntimeException e) {
                throw new IllegalStateException("transport=" + e.getStatus().getCode()
                        + (e.getStatus().getDescription() == null ? "" : " " + e.getStatus().getDescription()), e);
            }
        };
    }
}
