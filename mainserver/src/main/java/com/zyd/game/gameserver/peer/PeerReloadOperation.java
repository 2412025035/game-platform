package com.zyd.game.gameserver.peer;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.PeerResult;

/**
 * <b>入站操作 {@value #OPERATION}：收到别的服的广播后刷新本进程缓存</b>（可选再踢本服的在线玩家）。
 *
 * <h2>三种入站语义（靠 context 区分）</h2>
 * <ul>
 *   <li><b>不带额外键</b> → 刷真配置与玩法配置（{@link Target#reload()}），可带 {@code kick}；</li>
 *   <li><b>{@code tablesSnapshotId=<清单哈希>}</b> → 按快照换内容表（{@link Target#reloadTables(String)}）；</li>
 *   <li><b>{@code params=true}</b> → 只刷运营参数缓存（{@link Target#reloadParams()}，
 *       2026-12-09 加：GM 的「参数一键发布」用它）。
 *       这条<b>不参与指纹比对</b> —— 指纹由真配置与玩法配置拼成，运营参数的变化不在里面，
 *       拿去比会把「推了一批新参数」判成「内容没变」而静默跳过。</li>
 * </ul>
 *
 * <h2>它<b>不</b>转发</h2>
 * 这是防环的全部实现：只有发起方扇出，接收方刷新完就结束。所以这里没有「上游 / 跳数」，
 * 也不需要担心 A→B→A。要加「中转」能力时，必须先加跳数上限，否则一条配置发布能刷满整个集群。
 *
 * <h2>按 {@code requestId} 去重</h2>
 * 重试与运维连点会让同一次广播被投递两次；不去重就会把配置刷两遍、<b>人也踢两遍</b>
 * （第二次踢的是刚重连回来的玩家）。去重表只保留最近 {@value #DEDUPE_CAPACITY} 个 id，
 * 溢出丢最旧的 —— 一个固定大小的环形表比「按时间清理」少一个定时器，而这里的量级本来就极小。
 *
 * <h2>按配置指纹比对：<b>内容一样就不重读、也不踢人</b></h2>
 * {@code requestId} 只挡得住同一次广播的重复投递。运维分两次敲命令、或别的服先刷过一轮，
 * 都会是新的 {@code requestId} —— 但配置其实没变。所以入站时先比
 * {@code fingerprint}（发起方刚重读过，它的指纹就是库里的当前内容）：
 * <ul>
 *   <li><b>相同</b> → 回 {@code unchanged …}，<b>不刷新、不踢人</b>。这是版本比对最实际的收益：
 *       连点两次不会把全服踢两遍；</li>
 *   <li><b>不同或缺失</b> → 正常刷新（{@code kick=true} 再踢人）。缺失指纹的旧发起方仍然可用。</li>
 * </ul>
 *
 * <h2>口令</h2>
 * 配置里写了 {@code token} 就校验（不匹配回 {@code REJECTED/BAD_TOKEN}）。
 * 互调层本身没有鉴权（与跨服互调同级别，内网信任），口令是「谁能让我们刷新」的唯一收窄手段。
 *
 * <h2>顺序与失败</h2>
 * 与本地链路一致：<b>先刷新、刷新成功才踢人</b>。刷新失败直接抛（对端会收到 {@code FAILED}），
 * 而不是回一个「成功但没刷」的结论 —— 那种结论会让发起方以为整批都刷上了。
 *
 * <h2>并发</h2>
 * 处理器会被不同会话的 lane 并发调用；去重表用 {@link ReentrantLock} 保护（本模块禁用
 * {@code synchronized}）。刷新与踢人本身是线程安全的（缓存有锁、{@code UserService} 走在线表）。
 */
public final class PeerReloadOperation {

    /** 操作名（线上契约，不要改）。 */
    public static final String OPERATION = "reload.config";

    /** 去重表容量：够覆盖「一次发布的重试 + 连点」，又不至于占内存。 */
    static final int DEDUPE_CAPACITY = 64;

    /** 入站操作要做的事：刷新本进程缓存、可选踢本服在线玩家。 */
    public interface Target {

        /** 刷新本进程缓存，返回摘要（会原样回给发起方）。 */
        String reload();

        /** 把本服在线玩家踢下线，返回踢掉数。 */
        int kickAllOnlineUsers();

        /**
         * 本进程当前加载到的配置指纹（生产实现 = {@code EngineRuntimeExtension#configFingerprint()}：
         * 真配置两段 + 活动配置的玩法配置一段拼成）。
         *
         * <p><b>为什么它属于 Target</b>：比对与刷新必须看<b>同一份</b>快照 ——
         * 分开两个来源会出现「比的是旧的、刷的是新的」。
         */
        String fingerprint();

        /**
         * 按快照标识热更内容表（{@code reload.config} 带 {@code tablesSnapshotId} 时调用）。
         *
         * <p>默认不支持：没接入内容表快照库的部署收到这个参数应当明确拒绝，
         * 而不是回一个「刷新成功」却什么都没换。
         *
         * @param snapshotId 清单哈希
         * @return 人读摘要（含 {@code snapshot=}）
         */
        default String reloadTables(String snapshotId) {
            throw new PeerCallRejectedException("UNSUPPORTED_TABLES",
                    "本进程没有接入内容表快照库，不能用 reload.config 带 tablesSnapshotId"
                            + "（文件模式请用 reload_tables <目录>）");
        }

        /** 当前内容表快照标识；空串 = 未知 / 文件模式。 */
        default String tablesSnapshotId() {
            return "";
        }

        /**
         * 只刷新运营参数缓存（{@code reload.config} 带 {@code params=true} 时调用）。
         *
         * <p><b>为什么不复用 {@link #reload()}</b>：{@code reload()} 刷的是真配置与玩法配置，
         * 两类的失效判据是「内容指纹」；运营参数的判据是「哪一批 base」，
         * 而且它的读侧缓存（{@code GameParamCache}）是独立的一份。
         * 混在一起会让「推了一批参数」被指纹比较判成「内容没变」而静默跳过。
         *
         * <p>默认不支持：没有接入运营参数库的部署收到这个参数应当明确拒绝，
         * 而不是回一个「刷新成功」却什么都没刷。
         *
         * @return 人读摘要（含 {@code keys=}）
         */
        default String reloadParams() {
            throw new PeerCallRejectedException("UNSUPPORTED_PARAMS",
                    "本进程没有接入运营参数库，不能用 reload.config 带 params=true"
                            + "（单服部署请直接改 GM 覆盖，等一个参数刷新周期）");
        }
    }

    private static final ReentrantLock DEDUPE_LOCK = new ReentrantLock();

    private static final Map<String, Boolean> RECENT_REQUEST_IDS =
            new LinkedHashMap<String, Boolean>(16, 0.75f, false);

    private PeerReloadOperation() {
    }

    /**
     * 登记入站操作。<b>必须在 {@code PeerService} 启动之前调</b>（服务定义在启动时固定，
     * 之后登记不会生效，调用方只会看到 {@code UNSUPPORTED}）。
     *
     * @param target 刷新与踢人的目标（生产实现见 {@code EngineRuntimeExtension}）
     * @param config 提供可选的口令
     */
    public static void register(Target target, ReloadBroadcastConfig config) {
        String expectedToken = config == null ? "" : config.token();
        PeerOperations.register(OPERATION, call -> handle(call, target, expectedToken));
    }

    /**
     * 处理一次调用（包内可见：用例直接调它，不必起 gRPC）。
     *
     * @param call          一次互调请求
     * @param target        刷新与踢人的目标
     * @param expectedToken 期望口令；空串 = 不校验
     * @return 负载为空、上下文里带 {@code summary}（发起方读它做逐台结论）
     * @throws PeerCallRejectedException 口令不对 / 缺 {@code requestId}
     */
    static PeerResult handle(PeerCall call, Target target, String expectedToken) {
        String token = call.contextOrEmpty("token");
        if (!expectedToken.isEmpty() && !expectedToken.equals(token)) {
            throw new PeerCallRejectedException("BAD_TOKEN",
                    "口令不匹配：这个操作只接受配置里 token 一致的对端");
        }
        String requestId = call.contextOrEmpty("requestId");
        if (requestId.isEmpty()) {
            // 没有 requestId 就无法去重，重复投递会把配置刷两遍、人也踢两遍。
            throw new PeerCallRejectedException("NO_REQUEST_ID",
                    "缺少 requestId：发起方必须带它（重试与连点靠它去重）");
        }
        if (!markSeen(requestId)) {
            // 已经处理过：回一个成功结论（对端不需要重试），但<b>不再刷新、不再踢人</b>。
            return PeerResult.of(new byte[0], Map.of("summary", "duplicate requestId=" + requestId));
        }
        String tablesSnapshotId = call.contextOrEmpty("tablesSnapshotId");
        if (!tablesSnapshotId.isEmpty()) {
            return handleTables(call, target, requestId, tablesSnapshotId);
        }
        if (Boolean.parseBoolean(call.contextOrEmpty("params"))) {
            return handleParams(call, target, requestId);
        }
        String incomingFingerprint = call.contextOrEmpty("fingerprint");
        String localFingerprint = target.fingerprint();
        if (!incomingFingerprint.isEmpty() && incomingFingerprint.equals(localFingerprint)) {
            // 内容一样 = 同一个版本：重读只会白读一遍，踢人则会把刚重连回来的玩家再踢一次。
            MainLogger.defaultLog.info("<PeerReloadOperation> reload.config requestId={} 内容未变，跳过刷新"
                    + "（fingerprint={}）", requestId, localFingerprint);
            return PeerResult.of(new byte[0], Map.of("summary", "unchanged " + localFingerprint));
        }
        String summary = target.reload();
        boolean kick = Boolean.parseBoolean(call.contextOrEmpty("kick"));
        if (!kick) {
            MainLogger.defaultLog.info("<PeerReloadOperation> reload.config requestId={} 已刷新：{}"
                    + "（本进程 fingerprint {} → {}）", requestId, summary, localFingerprint, target.fingerprint());
            return PeerResult.of(new byte[0], Map.of("summary", summary));
        }
        int kicked = target.kickAllOnlineUsers();
        MainLogger.defaultLog.info("<PeerReloadOperation> reload.config requestId={} 已刷新并踢人：{} kicked={}"
                + "（本进程 fingerprint {} → {}）", requestId, summary, kicked, localFingerprint,
                target.fingerprint());
        return PeerResult.of(new byte[0], Map.of("summary", summary + " kicked=" + kicked));
    }

    /**
     * 处理「按快照标识换内容表」的分支。
     *
     * <p>与「刷数据库配置」分开：那一条比的是<b>配置指纹</b>（真配置 + 玩法配置），
     * 这一条比的是<b>内容表快照标识</b>。混用会让「推了同一份快照」被误判成「配置没变」。
     */
    private static PeerResult handleTables(PeerCall call, Target target, String requestId,
                                           String tablesSnapshotId) {
        String localTables = target.tablesSnapshotId();
        if (tablesSnapshotId.equals(localTables)) {
            MainLogger.defaultLog.info("<PeerReloadOperation> reload.config requestId={} 内容表已是该快照，"
                    + "跳过（snapshot={}）", requestId, localTables);
            return PeerResult.of(new byte[0], Map.of("summary", "unchanged tables=" + localTables));
        }
        String summary = target.reloadTables(tablesSnapshotId);
        boolean kick = Boolean.parseBoolean(call.contextOrEmpty("kick"));
        if (!kick) {
            MainLogger.defaultLog.info("<PeerReloadOperation> reload.config requestId={} 内容表已换：{}"
                    + "（{} → {}）", requestId, summary, localTables, target.tablesSnapshotId());
            return PeerResult.of(new byte[0], Map.of("summary", summary));
        }
        int kicked = target.kickAllOnlineUsers();
        MainLogger.defaultLog.info("<PeerReloadOperation> reload.config requestId={} 内容表已换并踢人：{}"
                + " kicked={}（{} → {}）", requestId, summary, kicked, localTables,
                target.tablesSnapshotId());
        return PeerResult.of(new byte[0], Map.of("summary", summary + " kicked=" + kicked));
    }

    /**
     * 处理「只刷运营参数」的分支。
     *
     * <p><b>为什么不比指纹</b>：指纹由真配置与玩法配置拼成，运营参数的变化不在里面 ——
     * 拿它比较会把「推了一批新参数」判成「内容没变」而静默跳过（正是这条分支要解的问题）。
     * 幂等由 {@code requestId} 去重负责，重试不会把参数刷两遍。
     *
     * <p>默认不踢人：参数改了通常不需要玩家重连（与内容表热更同一条口径）。
     */
    private static PeerResult handleParams(PeerCall call, Target target, String requestId) {
        String summary = target.reloadParams();
        boolean kick = Boolean.parseBoolean(call.contextOrEmpty("kick"));
        if (!kick) {
            MainLogger.defaultLog.info("<PeerReloadOperation> reload.config(params) requestId={} 参数已刷新：{}",
                    requestId, summary);
            return PeerResult.of(new byte[0], Map.of("summary", summary));
        }
        int kicked = target.kickAllOnlineUsers();
        MainLogger.defaultLog.info("<PeerReloadOperation> reload.config(params) requestId={} 参数已刷新并踢人：{}"
                + " kicked={}", requestId, summary, kicked);
        return PeerResult.of(new byte[0], Map.of("summary", summary + " kicked=" + kicked));
    }

    /** 记下一个 requestId；已存在返回 {@code false}（= 重复投递）。 */
    private static boolean markSeen(String requestId) {
        DEDUPE_LOCK.lock();
        try {
            if (RECENT_REQUEST_IDS.containsKey(requestId)) {
                return false;
            }
            RECENT_REQUEST_IDS.put(requestId, Boolean.TRUE);
            while (RECENT_REQUEST_IDS.size() > DEDUPE_CAPACITY) {
                String oldest = RECENT_REQUEST_IDS.keySet().iterator().next();
                RECENT_REQUEST_IDS.remove(oldest);
            }
            return true;
        } finally {
            DEDUPE_LOCK.unlock();
        }
    }

    /** 清空去重表（<b>只给用例用</b>：进程内是单例，用例之间必须隔离）。 */
    static void clearDedupeForTest() {
        DEDUPE_LOCK.lock();
        try {
            RECENT_REQUEST_IDS.clear();
        } finally {
            DEDUPE_LOCK.unlock();
        }
    }
}
