package com.zyd.game.rpc.crossserver;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.warzone.consumer.WarZoneCrossServerModule;

/**
 * <b>按战区路由</b>：用跨服进程钉死的那份战区快照，把「发起服」解析成「战区组」。
 *
 * <p><b>上下文键（调用方必须给）</b>：{@code purpose}（用途）、{@code zone_id}（发起服）、
 * 可选 {@code snapshot_version}（调用方钉的版本；{@code 0} = 不校验）。
 *
 * <p><b>三种拒绝</b>（原因码原样回给调用方）：
 * <ul>
 *   <li>{@code INVALID_ARGUMENT}：缺 {@code purpose} / {@code zone_id}，或用途与本进程不一致；</li>
 *   <li>{@code VERSION_MISMATCH}：调用方钉的版本 ≠ 本进程钉死的（<b>不自动跟随</b> ——
 *       同一活动跨版本且两边都不报错，是最难查的形态）；</li>
 *   <li>{@code NO_ROUTE}：该服在本版本被排除（合法结果，不是错误）。</li>
 * </ul>
 *
 * <p><b>并发</b>：无状态（只持有模块引用），可跨线程共享。
 */
public final class WarZoneCrossServerRouter implements CrossServerRouter {

    /** 上下文键：用途。 */
    public static final String CONTEXT_PURPOSE = "purpose";

    /** 上下文键：调用方钉的版本（0 = 不校验）。 */
    public static final String CONTEXT_SNAPSHOT_VERSION = "snapshot_version";

    /** 上下文键：发起方的服。 */
    public static final String CONTEXT_ZONE_ID = "zone_id";

    /** 原因码：版本不符。 */
    public static final String REASON_VERSION_MISMATCH = "VERSION_MISMATCH";

    /** 原因码：该服在本版本被排除。 */
    public static final String REASON_NO_ROUTE = "NO_ROUTE";

    /** 原因码：请求缺必要上下文 / 用途不符。 */
    public static final String REASON_INVALID_ARGUMENT = "INVALID_ARGUMENT";

    private final WarZoneCrossServerModule warzone;

    public WarZoneCrossServerRouter(WarZoneCrossServerModule warzone) {
        this.warzone = Objects.requireNonNull(warzone, "warzone");
    }

    @Override
    public Route route(PeerCall call) {
        String purpose = call.context(CONTEXT_PURPOSE);
        if (purpose == null || purpose.isBlank()) {
            throw new PeerCallRejectedException(REASON_INVALID_ARGUMENT,
                    "缺少 context「" + CONTEXT_PURPOSE + "」：战区路由要知道是哪个用途");
        }
        String pinnedPurpose = warzone.config().purpose();
        if (!purpose.equals(pinnedPurpose)) {
            throw new PeerCallRejectedException(REASON_INVALID_ARGUMENT,
                    "本跨服进程只服务 purpose=" + pinnedPurpose + "，收到 " + purpose);
        }

        long requestedVersion = parseLong(call.context(CONTEXT_SNAPSHOT_VERSION));
        long pinnedVersion = warzone.pinnedVersion();
        if (requestedVersion > 0 && requestedVersion != pinnedVersion) {
            throw new PeerCallRejectedException(REASON_VERSION_MISMATCH,
                    "版本不一致：请求钉 " + requestedVersion + "，本进程钉死 " + pinnedVersion
                            + "（不自动跟随，请让调用方按本进程的版本重发或重启本进程）",
                    Map.of(CONTEXT_SNAPSHOT_VERSION, Long.toString(pinnedVersion)));
        }

        String zoneText = call.context(CONTEXT_ZONE_ID);
        if (zoneText == null || zoneText.isBlank()) {
            throw new PeerCallRejectedException(REASON_INVALID_ARGUMENT,
                    "缺少 context「" + CONTEXT_ZONE_ID + "」：战区路由要知道是哪个服发起的");
        }
        int zoneId = parseInt(zoneText);
        WarZoneRef ref = warzone.route(zoneId).ref();
        if (ref == null) {
            throw new PeerCallRejectedException(REASON_NO_ROUTE,
                    "该服（zoneId=" + zoneId + "）在本版本被排除（合法结果，不要重试）");
        }

        Map<String, String> context = new LinkedHashMap<>();
        context.put(CONTEXT_SNAPSHOT_VERSION, Long.toString(pinnedVersion));
        context.put("group_index", Integer.toString(ref.groupIndex()));
        context.put("period_key", ref.periodKey());
        return new Route(ref.groupIndex(), context, ref);
    }

    private static long parseLong(String text) {
        if (text == null || text.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            throw new PeerCallRejectedException(REASON_INVALID_ARGUMENT,
                    "context 里的版本不是整数：「" + text + "」");
        }
    }

    private static int parseInt(String text) {
        try {
            return Integer.parseInt(text.trim());
        } catch (NumberFormatException e) {
            throw new PeerCallRejectedException(REASON_INVALID_ARGUMENT,
                    "context 里的 zone_id 不是整数：「" + text + "」");
        }
    }
}
