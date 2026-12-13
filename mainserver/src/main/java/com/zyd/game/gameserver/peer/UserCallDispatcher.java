package com.zyd.game.gameserver.peer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerResult;
import com.zyd.game.rpc.usercall.KickOutCodec;
import com.zyd.game.rpc.usercall.KickOutReply;
import com.zyd.game.rpc.usercall.KickOutRequest;

/**
 * <b>按用户调用的出口</b>：先在本进程执行，没完成再按 {@link UserCallRouter} 的候选逐个问对端。
 *
 * <p>调用方描述「调什么」（{@link UserCall}：操作名、编解码、本地执行、怎么读应答），本类负责
 * 「先问谁、后问谁、结论怎么汇总」。踢人是它的第一个用法（{@link #kickOut(long, String, String)}）；
 * 业务要加新的按用户操作，实现一个 {@link UserCall} 即可，不必改本类。
 *
 * <h2>为什么本地优先</h2>
 * 绝大多数请求的目标就在本进程（GM 敲的那台服）。先问本地省一次网络往返，也避免了
 * 「本服有这个人、却因为对端先完成了而把本服的他留着」这种分叉。
 *
 * <h2>为什么「第一个完成的进程就是目标」</h2>
 * 按用户调用不维护用户位置表（那是旧 userjob 的机器位置表，已删除）。所以只能问：
 * 有这个玩家的进程会回「完成了」，没有的回「不在这里」。第一个完成之后不必再问 ——
 * 但<b>已经问过的对端不会撤回</b>，所以同一 {@code requestId} 的重试靠接收方去重兜底。
 *
 * <h2>结论怎么读</h2>（{@link Result.Status}）
 * <ul>
 *   <li>{@code COMPLETED} —— 本地或某一台对端完成了（{@code peer} 里写清是哪一台）；</li>
 *   <li>{@code USER_NOT_HERE} —— 所有候选都明确回「这个玩家不在我这」；</li>
 *   <li>{@code NO_ROUTE} —— <b>路由解析失败</b>（知道用户在哪但没有该进程的互调地址，
 *       或完全不知道位置且没有候选）。这是配置问题，重发不会变好；</li>
 *   <li>{@code FAILED} —— 至少一个候选没给出确定结论（超时 / 拒绝 / 异常 / 仍在执行 / 内容冲突），
 *       <b>不能当成「玩家不在线」</b>：那种情况下重发是安全的（去重挡重复执行）。</li>
 * </ul>
 *
 * <h2>为什么 {@code DUPLICATE} 不等于成功</h2>：接收方去重表现在记的是<b>结论</b>，
 * 已完成的重试会原样重放；{@code DUPLICATE} 只剩「对方还在执行、还没定案」这一种含义。
 * 把它当成功，会把「第一次其实没做成」的重试报成成功。所以它落到 {@code FAILED}。
 *
 * <p><b>并发</b>：无状态（只持注入的实现），可跨线程共享。单次调用<b>顺序</b>问各台：对端数量是
 * 「几台到几十台」这个量级，并发带来的结果聚合复杂度不划算。
 */
public final class UserCallDispatcher {

    /** 本地踢人（生产实现：{@code UserService.instance::kickOutUser4Amdin}）。 */
    public interface LocalTarget {

        /** @return {@code true} = 这个用户此刻在本进程且已被踢 */
        boolean kickOut(long userId, String prompt);
    }

    /**
     * 调一台对端。<b>失败要抛</b>（与 {@code ReloadBroadcast.PeerCaller} 同一口径）。
     *
     * <p>{@code call} 的 {@code requestPayload} 实参是已按 {@link UserCall#codec()} 编好的请求负载。
     */
    public interface PeerCaller {

        PeerResult call(String peer, UserCall<?> call, byte[] requestPayload) throws Exception;
    }

    /** 一次通用调用的结论。 */
    public record Result<REP>(Status status, REP reply, String peer, String detail) {

        /** 结论的四类，含义见类说明「结论怎么读」。 */
        public enum Status {

            /** 本地或某台对端完成了这次调用。 */
            COMPLETED,

            /** 所有候选都明确回答「这个玩家不在我这」。 */
            USER_NOT_HERE,

            /** 路由解析失败（配置问题，重发不会变好）。 */
            NO_ROUTE,

            /** 至少一个候选没有给出确定结论；结果未知，重发是安全的。 */
            FAILED
        }

        /** 是否已完成。 */
        public boolean isCompleted() {
            return status == Status.COMPLETED;
        }
    }

    /** 一次踢人的结论（GM 应答用的形状；由 {@link Result} 换算）。 */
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

    /** 本地完成的标记（{@link Result#peer()} 的取值）。 */
    public static final String LOCAL = "local";

    private static final KickOutCodec KICK_OUT_CODEC = new KickOutCodec();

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
        Result<KickOutReply> result = call(userId, new KickOutCall(local, prompt, requestId));
        return switch (result.status()) {
            case COMPLETED -> LOCAL.equals(result.peer()) ? Outcome.localOk() : Outcome.peerOk(result.peer());
            case USER_NOT_HERE -> Outcome.userOffline();
            case NO_ROUTE -> Outcome.noRoute(result.detail());
            case FAILED -> Outcome.failed(result.detail());
        };
    }

    /**
     * 对某个玩家发起一次调用：本地优先，没完成再按候选逐个问对端。
     *
     * <p><b>请求在本地执行之前就编码并校验</b>：参数不合法（例如提示超长）时不会出现
     * 「本地已经做了、对端却因为载荷非法而拒绝」的分叉。
     *
     * @param userId 目标玩家
     * @param call   调用的描述（操作名、编解码、本地执行、应答判读）
     * @return 结论；{@link Result.Status#FAILED} 时明细里带逐台原因
     */
    public <REP> Result<REP> call(long userId, UserCall<REP> call) {
        String requestId = call.requestId();
        String operation = call.operation();
        byte[] requestPayload = call.codec().encodeRequest(call.arguments(userId));
        StringBuilder failures = new StringBuilder();
        boolean allNotHere = true;
        try {
            REP reply = call.callLocally(userId);
            if (call.completed(reply)) {
                return new Result<>(Result.Status.COMPLETED, reply, LOCAL, LOCAL);
            }
            if (!call.userNotHere(reply)) {
                // 既没完成、也不是「不在我这」：结果未知，不能算作「所有候选都说不在」。
                allNotHere = false;
                failures.append("\n  local reply=").append(call.describe(reply));
            }
        } catch (RuntimeException e) {
            // 例如离线撤销时 Redis 故障：不能当成「不在线」，也不能中断整批命令。
            // 继续询问候选节点；只有其它节点给出确定结论时才算完成。
            allNotHere = false;
            failures.append("\n  local FAIL ").append(e.getClass().getSimpleName())
                    .append(": ").append(e.getMessage());
            MainLogger.defaultLog.warn("<UserCallDispatcher> {} requestId={} 本地执行失败，继续询问候选对端："
                    + "userId={} error={}", operation, requestId, userId, e.toString());
        }
        List<String> candidates;
        try {
            candidates = router.candidates(userId);
        } catch (UserCallRouter.NoRouteException e) {
            // 配置问题不是「没拿到结论」：重发只会得到同一个答案，运维要据此补库（NodeId / nodeconfig）。
            MainLogger.defaultLog.warn("<UserCallDispatcher> {} requestId={} 路由解析失败"
                            + "（重发不会变好，先修配置）：userId={} reason={} message={}",
                    operation, requestId, userId, e.reason(), e.getMessage());
            if (!allNotHere) {
                return new Result<>(Result.Status.FAILED, null, null,
                        "本地执行失败且没有可用路由：" + failures + "\n  route=" + e.reason() + "：" + e.getMessage());
            }
            return new Result<>(Result.Status.NO_ROUTE, null, null, e.reason() + "：" + e.getMessage());
        }
        for (String peer : candidates) {
            try {
                PeerResult result = caller.call(peer, call, requestPayload);
                REP reply = decodeReply(call, result.payload());
                if (call.completed(reply)) {
                    // 成功（含「第一次已完成、应答丢失」的重试：去重表重放的是第一次的结论）。
                    MainLogger.defaultLog.info("<UserCallDispatcher> {} requestId={} 由对端完成："
                            + "peer={} userId={} reply={}", operation, requestId, peer, userId, call.describe(reply));
                    return new Result<>(Result.Status.COMPLETED, reply, peer, peer);
                }
                if (!call.userNotHere(reply)) {
                    // 其余结论（仍在执行 / 执行失败 / 内容冲突 / 自定义拒绝）都不是「不在我这」：
                    // 结果未知或失败，既不能报成功，也不能算「把所有候选都问过了」。
                    allNotHere = false;
                    failures.append('\n').append("  peer ").append(peer)
                            .append(" reply=").append(call.describe(reply));
                }
            } catch (Exception e) {
                // 没拿到结论：不能当成「不在线」—— 重发是安全的（去重挡重复执行）。
                allNotHere = false;
                failures.append('\n').append("  peer ").append(peer).append(" FAIL ").append(e.getMessage());
            }
        }
        if (allNotHere) {
            return new Result<>(Result.Status.USER_NOT_HERE, null, null, "所有候选都回答「这个玩家不在我这」");
        }
        return new Result<>(Result.Status.FAILED, null, null,
                "没有候选给出确定结论（重发安全，去重会挡重复执行）：" + failures);
    }

    /** 只做本地调用（没配对端 / 单服部署）：{@code candidates} 恒为空。 */
    public static UserCallRouter localOnly() {
        return userId -> List.of();
    }

    /**
     * 单服 / 未配置对端时的完整投递器：候选恒为空，调用器永远不会被调到。
     *
     * <p><b>为什么返回投递器而不是让调用方走另一条直调路径</b>：显式 user id 在任何部署下都该走
     * 同一套「本地优先」语义；两条路径会让「先问本地」的含义在有无配置时不一致。
     */
    public static UserCallDispatcher localOnly(LocalTarget local) {
        return new UserCallDispatcher(local, localOnly(), (peer, call, requestPayload) -> {
            throw new IllegalStateException("没有配置候选对端，不应该走到这里：" + peer);
        });
    }

    /**
     * 生产用的对端调用器：每次新建 gRPC 客户端、用完关闭（与 {@code ReloadBroadcast.grpcCaller}
     * 同一取舍：调用频率低，复用连接要回答「谁负责重连」，换来的收益是零）。
     *
     * <p><b>状态映射</b>：对端回 {@code OK} 时，业务结论在载荷里；{@code REJECTED}（常见于口令不对，
     * 说明<b>命令没执行</b>）与传输故障都<b>抛</b>，让调用方看到失败明细，而不是折成「不在线」。
     *
     * @param config 提供候选超时与可选口令
     */
    public static PeerCaller grpcCaller(UserCallConfig config) {
        return (peer, call, requestPayload) -> {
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
                PeerCallReply reply = client.call(call.operation(), context, requestPayload);
                if (!reply.ok()) {
                    throw new IllegalStateException("status=" + reply.status()
                            + (reply.reason().isEmpty() ? "" : " reason=" + reply.reason())
                            + (reply.message().isEmpty() ? "" : " message=" + reply.message()));
                }
                return PeerResult.of(reply.payload(), reply.context());
            } catch (io.grpc.StatusRuntimeException e) {
                throw new IllegalStateException("transport=" + e.getStatus().getCode()
                        + (e.getStatus().getDescription() == null ? "" : " " + e.getStatus().getDescription()), e);
            }
        };
    }

    @SuppressWarnings("unchecked")
    private static <REP> REP decodeReply(UserCall<REP> call, byte[] payload) {
        return (REP) call.codec().decodeReply(payload);
    }

    /**
     * 踢人作为 {@link UserCall} 的描述：本地动作是 {@link LocalTarget#kickOut}，
     * 「完成了」= 真的踢下线，「不在这里」= 本进程没有这个在线玩家。
     */
    static final class KickOutCall implements UserCall<KickOutReply> {

        private final LocalTarget local;

        private final String prompt;

        private final String requestId;

        KickOutCall(LocalTarget local, String prompt, String requestId) {
            this.local = local;
            this.prompt = prompt;
            this.requestId = requestId;
        }

        @Override
        public String operation() {
            return PeerKickOutOperation.OPERATION;
        }

        @Override
        public KickOutCodec codec() {
            return KICK_OUT_CODEC;
        }

        @Override
        public String requestId() {
            return requestId;
        }

        @Override
        public Object[] arguments(long userId) {
            return new Object[] {new KickOutRequest(userId, prompt, requestId)};
        }

        @Override
        public KickOutReply callLocally(long userId) {
            return local.kickOut(userId, prompt) ? KickOutReply.ok() : KickOutReply.userOffline();
        }

        @Override
        public boolean completed(KickOutReply reply) {
            return reply.kicked();
        }

        @Override
        public boolean userNotHere(KickOutReply reply) {
            return KickOutReply.USER_OFFLINE.equals(reply.reason());
        }

        @Override
        public String describe(KickOutReply reply) {
            return reply.reason();
        }
    }
}
