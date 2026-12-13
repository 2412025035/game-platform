package com.zyd.game.gameserver.peer;

import java.util.Map;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.rpc.usercall.KickOutCodec;
import com.zyd.game.rpc.usercall.KickOutReply;
import com.zyd.game.rpc.usercall.KickOutRequest;
import com.zyd.game.rpc.usercall.RequestIdDedup;
import com.zyd.game.rpc.usercall.UserCallContract;

/**
 * <b>入站操作 {@value #OPERATION}：别的进程让我们把某个用户踢下线</b>（RPC04 第一条链路）。
 *
 * <h2>它做什么</h2>
 * 去重 → 在本进程找这个在线用户 → 踢 → 回 {@code OK} / {@code USER_OFFLINE} / {@code DUPLICATE}。
 *
 * <h2>三条必须守住的口径</h2>
 * <ul>
 *   <li><b>用户不在本进程要显式回 {@code USER_OFFLINE}</b>（不是抛异常、也不是静默成功）：
 *       抛异常会让调用方以为「对端坏了」并重试，而重试永远不会成功；静默成功则让 GM
 *       以为人已经被踢了；</li>
 *   <li><b>{@code requestId} 去重记的是「结论」而不是「见过」</b>（{@link RequestIdDedup}，容量 64 FIFO）：
 *       重试拿到第一次的结论 —— 第一次是 {@code USER_OFFLINE}，重试仍是 {@code USER_OFFLINE}；
 *       第一次真的踢了，重试仍是 {@code OK}。只有<b>还在执行中</b>才回 {@code DUPLICATE}
 *       （那是「尚未定案」，调用方不能当成功）；同一个 {@code requestId} 配了<b>不同内容</b>（换了用户或提示）
 *       回 {@code REQUEST_ID_CONFLICT}，既不执行也不重放第一次的结论；</li>
 *   <li><b>先占用再去执行</b>：反过来的话「执行成功、应答丢失」的重试会再执行一次。
 *       执行抛异常时记为 {@code EXECUTION_FAILED} 并原样抛出：结果未知，重试也不再重放执行
 *       （at-most-once；要重来必须换 {@code requestId}）。</li>
 * </ul>
 *
 * <h2>不在这里做的事</h2>
 * 路由（怎么找到「哪个进程有这个用户」）不在这里 —— 那是出站侧的 {@code UserCallRouter}。
 * 本类只回答「请求到了我这里，我该做什么」。
 *
 * <h2>并发</h2>
 * 处理器会被不同会话的 lane 并发调用；去重表自带锁，{@link Target} 的实现必须线程安全
 * （生产实现 {@code UserService.kickOutUser4Amdin} 走在线表，满足）。
 */
public final class PeerKickOutOperation {

    /** 操作名：由契约前缀 + 方法名生成（{@code user.call} + {@code kickOut}），线上契约不要改。 */
    public static final String OPERATION = "user.call.kickOut";

    /** 契约方法名（注册 codec 时的键，必须与 {@link UserCallContract#kickOut} 一致）。 */
    static final String METHOD_KICK_OUT = "kickOut";

    /** 入站要做的动作：把本进程的在线用户踢下线。 */
    public interface Target {

        /**
         * 踢人。
         *
         * @return {@code true} = 这个用户此刻在本进程且已被踢；{@code false} = 不在本进程
         */
        boolean kickOut(long userId, String prompt);
    }

    private PeerKickOutOperation() {
    }

    /**
     * 登记入站操作，不校验口令。
     *
     * @param target 踢人动作（生产实现见 {@code PeerExtension}）
     */
    public static void register(Target target) {
        register(target, "");
    }

    /**
     * 登记入站操作，并按配置校验口令。<b>必须在 {@code PeerService} 启动之前调</b>
     * （服务定义在启动时固定）。
     *
     * <p><b>为什么口令在业务之前校验</b>：互调层没有鉴权（内网信任），而这个操作能把玩家踢下线。
     * 配了 {@code token} 就该让「谁能踢人」从「能连到端口的人」收窄成「知道口令的人」；
     * 校验放在去重与执行之前，错口令连去重表都不写。
     *
     * <p><b>不匹配时回 {@code REJECTED/BAD_TOKEN}</b>，不是静默成功、也不是 {@code FAILED}：
     * 前者会让运维以为踢成功了，后者会被调用方当成「对端坏了」去重试 —— 而重试永远不会成功。
     *
     * @param target        踢人动作（生产实现见 {@code PeerExtension}）
     * @param expectedToken 期望口令；空串 = 不校验
     */
    public static void register(Target target, String expectedToken) {
        // 本契约只有一个操作，所以逐个登记不会破坏「要么全上、要么全不上」——
        // 将来加方法时要改用 registerContract 或其等价的事前冲突检查。
        for (Map.Entry<String, PeerCallHandler> entry : bind(target, expectedToken).entrySet()) {
            PeerOperations.register(entry.getKey(), entry.getValue());
        }
    }

    /** 绑定出处理器表（包内可见：用例要能测口令，而不碰进程级的 {@link PeerOperations}）。 */
    static Map<String, PeerCallHandler> bind(Target target, String expectedToken) {
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(UserCallContract.class,
                new KickOutService(target, new RequestIdDedup()),
                Map.of(METHOD_KICK_OUT, new KickOutCodec()));
        return TokenGuard.guard(handlers, expectedToken);
    }

    /** 契约实现：去重 → 踢人 → 结论。包内可见，用例可直接构造（不必起 gRPC）。 */
    static final class KickOutService implements UserCallContract {

        private final Target target;

        private final RequestIdDedup dedup;

        KickOutService(Target target, RequestIdDedup dedup) {
            this.target = target;
            this.dedup = dedup;
        }

        @Override
        public KickOutReply kickOut(KickOutRequest request) {
            String requestId = request.requestId();
            String fingerprint = request.contentFingerprint();
            long evictionsBefore = dedup.evictions();
            RequestIdDedup.Attempt attempt = dedup.begin(requestId, fingerprint);
            if (dedup.evictions() != evictionsBefore) {
                // 并发请求也可能刚好挤掉了一条：这里只作提示，说明重试窗口正在被新请求挤占。
                MainLogger.defaultLog.warn("<PeerKickOutOperation> 去重表发生淘汰（累计 {} 条）："
                        + "被淘汰的 requestId 再来会被当成第一次执行", dedup.evictions());
            }
            if (attempt.verdict() == RequestIdDedup.Verdict.REPLAY) {
                // 已经定案：**重放第一次的结论**。回笼统的 DUPLICATE 会让「第一次不在线」的重试
                // 被调用方误读成「做过了」，那是把人没被踢报成成功。
                String concluded = attempt.outcome();
                MainLogger.defaultLog.info("<PeerKickOutOperation> user.call.kickOut requestId={} 重复投递，"
                        + "重放原结论：userId={} reason={}", requestId, request.userId(), concluded);
                return new KickOutReply(KickOutReply.OK.equals(concluded), concluded);
            }
            if (attempt.verdict() == RequestIdDedup.Verdict.IN_PROGRESS) {
                // 还在执行中：既不能执行第二次，也不能报成功 —— 结论尚未定案。
                MainLogger.defaultLog.warn("<PeerKickOutOperation> user.call.kickOut requestId={} 仍在执行中，"
                        + "本次既不执行也不报成功：userId={}", requestId, request.userId());
                return KickOutReply.duplicate();
            }
            if (attempt.verdict() == RequestIdDedup.Verdict.CONFLICT) {
                // 同一个 requestId 配了不同的内容：这不是重试，不能执行，也不能把第一次的结论回给它
                // （「用户 A 不在线」会被回给用户 B 的请求）。多半是调用方的幂等键生成有误。
                MainLogger.defaultLog.warn("<PeerKickOutOperation> user.call.kickOut requestId={} 与之前的请求"
                        + "内容不同（按调用方错误拒绝，未执行）：userId={}", requestId, request.userId());
                return KickOutReply.requestIdConflict();
            }
            boolean kicked;
            try {
                kicked = target.kickOut(request.userId(), request.prompt());
            } catch (RuntimeException e) {
                // 异常可能发生在副作用之后：记为终态，重试不再重放执行（at-most-once）。
                dedup.complete(requestId, fingerprint, KickOutReply.EXECUTION_FAILED);
                MainLogger.defaultLog.error("<PeerKickOutOperation> user.call.kickOut requestId={} 执行抛异常，"
                        + "记为 EXECUTION_FAILED（重试不会重放执行）：userId={}", requestId, request.userId(), e);
                throw e;
            }
            if (!kicked) {
                // 不在本进程是**正常结论**：调用方据此去问别的服，或回 GM「这个人不在线」。
                dedup.complete(requestId, fingerprint, KickOutReply.USER_OFFLINE);
                MainLogger.defaultLog.info("<PeerKickOutOperation> user.call.kickOut requestId={} 目标用户不在本进程："
                        + "userId={}（回 USER_OFFLINE）", requestId, request.userId());
                return KickOutReply.userOffline();
            }
            dedup.complete(requestId, fingerprint, KickOutReply.OK);
            MainLogger.defaultLog.info("<PeerKickOutOperation> user.call.kickOut requestId={} 已踢下线：userId={}",
                    requestId, request.userId());
            return KickOutReply.ok();
        }
    }
}
