package com.zyd.game.crossserver;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.rpc.crossserver.CrossServerRouter;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallRejectedException;

/**
 * <b>跨服入站的硬校验路由</b>：这个请求该由本进程的哪个逻辑战区单元处理。
 *
 * <p><b>为什么它比通用路由严格</b>：{@code WarZoneCrossServerRouter} 只回答「按战区该去哪一组」，
 * 它假设「本进程就是那一组的承载者」。本类额外回答三件事 —— 这一组是不是<b>我</b>的、
 * <b>第几代</b>的、<b>那个版本</b>的。缺一条就会出现「请求打到错的机器」或「旧代次的写包被当成合法」。
 *
 * <p><b>拒绝原因码</b>（原样回给调用方，调用方据此决定是否刷路由）：
 * <ul>
 *   <li>{@code INVALID_ARGUMENT}：缺 {@code purpose} / {@code snapshot_version} / {@code group_index}；</li>
 *   <li>{@code VERSION_MISMATCH}：本进程没有那个版本的槽（或已卸载）；</li>
 *   <li>{@code MIGRATING}：那个版本在收尾（只跑结算，不再接新请求）；</li>
 *   <li>{@code NOT_READY}：槽刚创建尚未激活；</li>
 *   <li>{@code NOT_OWNER}：租约不在本进程或已被本地自裁；</li>
 *   <li>{@code EPOCH_MISMATCH}：调用方钉的代次与本地不一致（响应 context 带回本地代次）。</li>
 * </ul>
 *
 * <p><b>并发</b>：无状态（只持有各 purpose 的运行时不变量引用），可跨线程共享。
 */
public final class ShardedCrossServerRouter implements CrossServerRouter {

    public static final String CONTEXT_PURPOSE = "purpose";

    public static final String CONTEXT_SNAPSHOT_VERSION = "snapshot_version";

    public static final String CONTEXT_GROUP_INDEX = "group_index";

    public static final String CONTEXT_OWNER_EPOCH = "owner_epoch";

    public static final String REASON_INVALID_ARGUMENT = "INVALID_ARGUMENT";

    public static final String REASON_VERSION_MISMATCH = "VERSION_MISMATCH";

    public static final String REASON_MIGRATING = "MIGRATING";

    public static final String REASON_NOT_READY = "NOT_READY";

    public static final String REASON_NOT_OWNER = "NOT_OWNER";

    public static final String REASON_EPOCH_MISMATCH = "EPOCH_MISMATCH";

    private final Map<String, FeatureRuntime> runtimes;

    private final LeaseRegistry leases;

    public ShardedCrossServerRouter(Map<String, FeatureRuntime> runtimes, LeaseRegistry leases) {
        Objects.requireNonNull(runtimes, "runtimes");
        this.runtimes = Map.copyOf(runtimes);
        this.leases = Objects.requireNonNull(leases, "leases");
    }

    @Override
    public Route route(PeerCall call) {
        String purpose = call.context(CONTEXT_PURPOSE);
        if (purpose == null || purpose.isBlank()) {
            throw new PeerCallRejectedException(REASON_INVALID_ARGUMENT,
                    "缺少 context「" + CONTEXT_PURPOSE + "」：跨服要知道是哪个玩法");
        }
        FeatureRuntime runtime = runtimes.get(purpose);
        if (runtime == null) {
            throw new PeerCallRejectedException(REASON_INVALID_ARGUMENT,
                    "本进程没有启用 purpose=" + purpose + "（已启用：" + runtimes.keySet() + "）");
        }
        long snapshotVersion = parseLong(call, CONTEXT_SNAPSHOT_VERSION);
        int groupIndex = parseInt(call, CONTEXT_GROUP_INDEX);
        long requestedEpoch = optionalLong(call, CONTEXT_OWNER_EPOCH);

        VersionSlot slot = runtime.slot(snapshotVersion).orElseThrow(() -> new PeerCallRejectedException(
                REASON_VERSION_MISMATCH, "本进程没有 " + purpose + "@v" + snapshotVersion + " 的槽"
                + "（不自动跟随新版本：请让调用方按控制面发布的路由重发）"));
        switch (slot.state()) {
            case NEW -> throw new PeerCallRejectedException(REASON_NOT_READY,
                    slot.purpose() + "@v" + snapshotVersion + " 尚未激活");
            case DRAINING -> throw new PeerCallRejectedException(REASON_MIGRATING,
                    slot.purpose() + "@v" + snapshotVersion + " 正在收尾（只跑结算，不再接新请求）");
            // 卸载后**不能**回 VERSION_MISMATCH：交接把某一版本的最后一组切走时，这一版本在本进程就
            // 卸载了，而调用方手里的路由表还指着本进程。两种码的区别在于「调用方该做什么」——
            // 只有 NOT_OWNER 会触发游戏服刷新路由（VERSION_MISMATCH 只是「你这个版本不对」），
            // 于是回 VERSION_MISMATCH 会让它一直打到本进程而永远不自我修正。
            // 2026-12-10 交接端到端用例实测踩到（原主排空后立刻回「已卸载」，调用方卡死）。
            // 「本进程根本没这个版本」仍走上面 orElseThrow 的 VERSION_MISMATCH：那才是真正的版本不符。
            case UNLOADED -> throw new PeerCallRejectedException(REASON_NOT_OWNER,
                    slot.purpose() + "@v" + snapshotVersion + " 在本进程已卸载（交接完成或该期结束）："
                            + "请刷新路由", Map.of(CONTEXT_SNAPSHOT_VERSION, Long.toString(snapshotVersion),
                    CONTEXT_GROUP_INDEX, Integer.toString(groupIndex)));
            case ACTIVE -> {
                // 继续校验归属
            }
        }

        ShardKey key = new ShardKey(purpose, snapshotVersion, groupIndex);
        if (!leases.serves(key)) {
            throw new PeerCallRejectedException(REASON_NOT_OWNER,
                    "第 " + groupIndex + " 组当前不由本进程服务（租约不在本地或被自裁）",
                    Map.of(CONTEXT_SNAPSHOT_VERSION, Long.toString(snapshotVersion),
                            CONTEXT_GROUP_INDEX, Integer.toString(groupIndex)));
        }
        long localEpoch = leases.epochOf(key);
        if (requestedEpoch > 0 && requestedEpoch != localEpoch) {
            throw new PeerCallRejectedException(REASON_EPOCH_MISMATCH,
                    "调用方钉的代次 " + requestedEpoch + " 与本地 " + localEpoch + " 不一致",
                    Map.of(CONTEXT_OWNER_EPOCH, Long.toString(localEpoch)));
        }
        WarZoneUnit unit = slot.unit(groupIndex).orElseThrow(() -> new PeerCallRejectedException(REASON_NOT_OWNER,
                "第 " + groupIndex + " 组有租约但没有装载单元（装载失败或正在卸载）"));

        Map<String, String> context = new LinkedHashMap<>();
        context.put(CONTEXT_SNAPSHOT_VERSION, Long.toString(snapshotVersion));
        context.put(CONTEXT_GROUP_INDEX, Integer.toString(groupIndex));
        context.put(CONTEXT_OWNER_EPOCH, Long.toString(localEpoch));
        return new Route(groupIndex, context, unit);
    }

    private static long parseLong(PeerCall call, String key) {
        String text = call.context(key);
        if (text == null || text.isBlank()) {
            throw new PeerCallRejectedException(REASON_INVALID_ARGUMENT, "缺少 context「" + key + "」");
        }
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            throw new PeerCallRejectedException(REASON_INVALID_ARGUMENT, "context「" + key + "」不是整数：" + text);
        }
    }

    private static int parseInt(PeerCall call, String key) {
        String text = call.context(key);
        if (text == null || text.isBlank()) {
            throw new PeerCallRejectedException(REASON_INVALID_ARGUMENT, "缺少 context「" + key + "」");
        }
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            throw new PeerCallRejectedException(REASON_INVALID_ARGUMENT, "context「" + key + "」不是整数：" + text);
        }
    }

    private static long optionalLong(PeerCall call, String key) {
        String text = call.context(key);
        if (text == null || text.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            throw new PeerCallRejectedException(REASON_INVALID_ARGUMENT, "context「" + key + "」不是整数：" + text);
        }
    }
}
