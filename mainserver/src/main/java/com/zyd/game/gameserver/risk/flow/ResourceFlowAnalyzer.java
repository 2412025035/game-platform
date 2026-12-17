package com.zyd.game.gameserver.risk.flow;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>从物品流水聚合资源流向（纯计算）</b>。
 *
 * <h2>为什么从流水而不是新表</h2>
 * {@code user_item_ledger} 已经记了每一次变更的 {@code UserId}、{@code DefineId}、{@code Delta}、
 * {@code Reason} 与幂等的 {@code CommandId}。羊号喂养、工作室套利最终都会表现为
 * 「某个原因下、某个账号的大额净流出 / 净流入」，这从现有账上就能算出来，
 * 再加一张表只会多一份可能对不上的数据。
 *
 * <h2>一条边是什么</h2>
 * 同一 {@link LedgerRow#commandId()} 下的多行归为一组（一笔业务命令），
 * 组内按 (UserId, ItemType, DefineId) 把 {@code Delta} 求和：
 * <ul>
 *   <li>净流出为负、净流入为正；</li>
 *   <li>同一组里既有正又有负 → 是一笔<b>转移</b>（跨用户），记 {@link FlowEdge#transferred()}；</li>
 *   <li>只有一侧 → 是产出或消耗，不是转移。</li>
 * </ul>
 *
 * <h2>为什么不做对手方匹配</h2>
 * 流水里没有「转给谁」的字段；从命令 id 猜对手方是不可靠的推断。
 * 本类只输出可验证的事实（谁在哪个原因下净进/净出了多少），团伙匹配交给离线分析。
 *
 * <p><b>并发</b>：无状态，纯函数。
 */
public final class ResourceFlowAnalyzer {

    /**
     * 流水的一行（与 {@code user_item_ledger} 对应，只取分析需要的列）。
     *
     * @param commandId 命令幂等键（同一笔业务命令的多行共享它）
     * @param userId    用户 id
     * @param itemType  种类（currency / prop）
     * @param defineId  定义 id
     * @param delta     增量；负 = 扣减
     * @param reason    变更原因（{@code ItemChangeReason}）
     */
    public record LedgerRow(String commandId, long userId, String itemType, int defineId,
                            long delta, String reason) {

        public LedgerRow {
            if (commandId == null || commandId.isBlank()) {
                throw new IllegalArgumentException("commandId 不能为空");
            }
            if (userId <= 0) {
                throw new IllegalArgumentException("userId 必须为正：" + userId);
            }
            if (itemType == null || itemType.isBlank()) {
                throw new IllegalArgumentException("itemType 不能为空");
            }
            if (reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("reason 不能为空");
            }
        }
    }

    /**
     * 一条净流向。
     *
     * @param commandId  命令 id
     * @param reason     变更原因
     * @param userId     用户 id
     * @param itemType   种类
     * @param defineId   定义 id
     * @param netDelta   该用户在该命令下的净增量（负 = 净流出）
     * @param transferred 该命令是否同时存在相反方向的增量（跨用户转移）
     */
    public record FlowEdge(String commandId, String reason, long userId, String itemType,
                           int defineId, long netDelta, boolean transferred) {
    }

    private ResourceFlowAnalyzer() {
    }

    /**
     * 聚合。
     *
     * @param rows 流水行（可空）
     * @return 按 (命令 id 升序, 净流出在前, 用户 id 升序) 排列的边
     */
    public static List<FlowEdge> analyze(List<LedgerRow> rows) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        // 命令 → (键 → 净增量)，并在组内记「是否有正」「是否有负」。
        Map<String, Map<Key, long[]>> byCommand = new LinkedHashMap<>();
        Map<String, String> reasonOfCommand = new LinkedHashMap<>();
        for (LedgerRow row : rows) {
            reasonOfCommand.putIfAbsent(row.commandId(), row.reason());
            Map<Key, long[]> legs = byCommand.computeIfAbsent(row.commandId(), k -> new LinkedHashMap<>());
            long[] leg = legs.computeIfAbsent(new Key(row.userId(), row.itemType(), row.defineId()),
                    k -> new long[3]);
            leg[0] += row.delta();
            if (row.delta() > 0) {
                leg[1] = 1;
            } else if (row.delta() < 0) {
                leg[2] = 1;
            }
        }
        List<FlowEdge> edges = new ArrayList<>();
        byCommand.forEach((commandId, legs) -> {
            boolean hasPositive = legs.values().stream().anyMatch(leg -> leg[1] == 1);
            boolean hasNegative = legs.values().stream().anyMatch(leg -> leg[2] == 1);
            boolean transferred = hasPositive && hasNegative;
            String reason = reasonOfCommand.get(commandId);
            legs.forEach((key, leg) -> {
                if (leg[0] != 0) {
                    edges.add(new FlowEdge(commandId, reason, key.userId(), key.itemType(),
                            key.defineId(), leg[0], transferred));
                }
            });
        });
        edges.sort(Comparator.comparing(FlowEdge::commandId)
                .thenComparing(edge -> Long.signum(edge.netDelta()))
                .thenComparingLong(FlowEdge::userId));
        return edges;
    }

    /**
     * 按玩家汇总净流量（正 = 净获得，负 = 净流出），用于挑出「大额净流出」的号。
     *
     * @param edges 已经聚合过的边
     * @return 玩家 → 净总量，按净量降序
     */
    public static Map<Long, Long> netByUser(List<FlowEdge> edges) {
        Map<Long, Long> net = new LinkedHashMap<>();
        if (edges != null) {
            for (FlowEdge edge : edges) {
                net.merge(edge.userId(), edge.netDelta(), Long::sum);
            }
        }
        List<Map.Entry<Long, Long>> sorted = new ArrayList<>(net.entrySet());
        sorted.sort(Map.Entry.<Long, Long>comparingByValue().reversed()
                .thenComparing(Map.Entry.comparingByKey()));
        Map<Long, Long> ordered = new LinkedHashMap<>();
        sorted.forEach(entry -> ordered.put(entry.getKey(), entry.getValue()));
        return ordered;
    }

    private record Key(long userId, String itemType, int defineId) {
    }
}
