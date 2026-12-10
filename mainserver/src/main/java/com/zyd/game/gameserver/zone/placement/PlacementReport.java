package com.zyd.game.gameserver.zone.placement;

import java.util.Map;
import java.util.function.Function;

/**
 * <b>归属/路由的可读报告</b>：管理命令与周期日志共用同一份格式。
 *
 * <p><b>为什么单独成类</b>：报告要能被用例直接断言（不依赖 {@code UserService} / {@code ZoneService}
 * 单例），也要能同时服务「GM 敲命令看一次」与「周期日志留一条」。把拼接写在
 * {@code AdminHandler} 里会让这两条路径各写一份，格式必然漂移。
 *
 * <p><b>读法</b>：
 * <ul>
 *   <li>{@code placement.ageMs} 持续增大 = 刷新停了或控制面连不上，先看 {@code refreshFailure}；</li>
 *   <li>{@code deniedNotOwner} 大于 0 = 路由指向了已失权的节点，先查归属/配置，不要调容量；</li>
 *   <li>{@code routedToStaticFallback} 大于 0 = 有单元没有归属快照，走了旧的
 *       {@code ZoneResource.NodeId} 口径；P0 允许，P1 要逐步收敛到 0；</li>
 *   <li>{@code onlineUsers=n/a} = 该单元不在本机，在线数只能由持有它的节点回答。</li>
 * </ul>
 *
 * <p><b>并发</b>：无状态，可被任意线程调用。
 */
public final class PlacementReport {

    private PlacementReport() {
    }

    /**
     * 拼一份完整报告（管理命令用）：头部 + 计数 + <b>全部单元</b>。
     *
     * @param snapshot           当前快照（不能为 {@code null}）
     * @param stats              计数（不能为 {@code null}）
     * @param localNodeId        本进程节点 id；{@code <= 0} = 未知
     * @param nowMs              当前时刻（用于算租约剩余）
     * @param ageMs              快照年龄；{@code -1} = 还没成功加载
     * @param lastError          最近一次刷新失败的原因；空串 = 没有失败
     * @param onlineUsersOfUnit  单元在线数；返回 {@code null}/负数时显示 {@code n/a}
     * @param sourceName         来源名
     */
    public static String describe(PlacementSnapshot snapshot, PlacementStats stats, int localNodeId,
                                  long nowMs, long ageMs, String lastError,
                                  Function<Integer, Integer> onlineUsersOfUnit, String sourceName) {
        StringBuilder sb = header(snapshot, stats, localNodeId, ageMs, lastError, sourceName);
        for (UnitPlacement placement : snapshot.units().values()) {
            appendUnit(sb, placement, nowMs, onlineUsersOfUnit, localNodeId);
        }
        return sb.toString();
    }

    /**
     * 周期日志用：头部 + 计数 + <b>只列非 ACTIVE 的单元</b> + 异常单元数。
     *
     * <p><b>为什么不全列</b>：正常部署里绝大多数单元是 {@code ACTIVE}，每 60 秒把几百行
     * 正常单元打进日志只会把异常行淹掉。管理命令要全量，日志只要「不正常的那几个」。
     *
     * <p>{@code unit.abnormal:0} 也要打：它是「这一刻确实扫过、且没有异常」的证据；
     * 不打这一行时，「没有异常」与「报告没跑」长得一样。
     */
    public static String summary(PlacementSnapshot snapshot, PlacementStats stats, int localNodeId,
                                 long nowMs, long ageMs, String lastError, String sourceName) {
        StringBuilder sb = header(snapshot, stats, localNodeId, ageMs, lastError, sourceName);
        int abnormal = 0;
        for (UnitPlacement placement : snapshot.units().values()) {
            if (placement.state() != PlacementState.ACTIVE) {
                appendUnit(sb, placement, nowMs, null, localNodeId);
                abnormal++;
            }
        }
        sb.append("unit.abnormal:").append(abnormal).append('\n');
        return sb.toString();
    }

    private static StringBuilder header(PlacementSnapshot snapshot, PlacementStats stats, int localNodeId,
                                        long ageMs, String lastError, String sourceName) {
        StringBuilder sb = new StringBuilder(512);
        sb.append("placement.source:").append(sourceName).append('\n');
        sb.append("placement.version:").append(snapshot.version()).append('\n');
        sb.append("placement.loadedAtMs:").append(snapshot.loadedAtMs()).append('\n');
        sb.append("placement.ageMs:").append(ageMs < 0 ? "n/a" : ageMs).append('\n');
        sb.append("placement.localNodeId:").append(localNodeId).append('\n');
        sb.append("placement.unitCount:").append(snapshot.unitCount()).append('\n');
        sb.append("placement.states:");
        Map<PlacementState, Integer> stateCounts = snapshot.stateCounts();
        boolean first = true;
        for (PlacementState state : PlacementState.values()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            sb.append(state.name()).append('=').append(stateCounts.getOrDefault(state, Integer.valueOf(0)));
        }
        sb.append('\n');
        sb.append("placement.lastError:").append(lastError == null ? "" : lastError).append('\n');
        for (Map.Entry<String, Long> entry : stats.snapshot().entrySet()) {
            sb.append("placement.").append(entry.getKey()).append(':').append(entry.getValue()).append('\n');
        }
        return sb;
    }

    private static void appendUnit(StringBuilder sb, UnitPlacement placement, long nowMs,
                                   Function<Integer, Integer> onlineUsersOfUnit, int localNodeId) {
        Integer online = onlineUsersOfUnit == null ? null : onlineUsersOfUnit.apply(placement.unitId());
        sb.append("unit.").append(placement.unitId())
                .append(":owner=").append(placement.ownerNodeId())
                .append(" epoch=").append(placement.ownerEpoch())
                .append(" state=").append(placement.state().name())
                .append(" leaseRemainingMs=").append(placement.leaseRemainingMs(nowMs))
                .append(" onlineUsers=").append(online == null || online.intValue() < 0 ? "n/a" : online)
                .append(" local=").append(localNodeId > 0 && placement.ownerNodeId() == localNodeId)
                .append('\n');
    }
}
