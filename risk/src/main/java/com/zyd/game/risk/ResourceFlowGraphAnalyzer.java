package com.zyd.game.risk;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * <b>资源转移图分析（纯计算，离线任务用）</b>：把「账号 → 账号」的转移边聚成有向加权图，
 * 找出三类可疑结构。
 *
 * <h2>三类结构</h2>
 * <ul>
 *   <li><b>汇聚</b>（{@link Kind#CONVERGENCE}）：多个来源账号把资源集中转给同一个账号，
 *       典型是多个小号喂一个大号 / 收赃号。</li>
 *   <li><b>环路</b>（{@link Kind#CYCLE}）：强连通分量里至少两个账号，资源转一圈又回来，
 *       典型是洗号、刷活动奖励。</li>
 *   <li><b>高频</b>（{@link Kind#BURST}）：同一对账号在短时间窗内反复转移，
 *       典型是脚本化的自动化转移。</li>
 * </ul>
 *
 * <h2>为什么只输出团伙、不输出处置</h2>
 * 图结构只能说明「这些号之间存在异常的资源流动」，不能证明违规（亲友互转、联盟互助也会形成图）。
 * 处置必须由人工审核或更高层的评分决定；本类只给出可复核的 id 集合与理由。
 *
 * <h2>为什么是纯计算</h2>
 * 输入就是边列表，不连库、不读 Redis：离线任务负责取数，规则可以脱离存储单独断言。
 *
 * <p><b>并发</b>：无状态，纯函数。
 */
public final class ResourceFlowGraphAnalyzer {

    /**
     * 一条资源转移。
     *
     * @param fromId       转出账号
     * @param toId         转入账号
     * @param resourceType 资源种类（如 currency / prop）
     * @param amount       数量（必须为正）
     * @param tsMs         发生时间（毫秒时间戳）
     */
    public record Transfer(long fromId, long toId, String resourceType, long amount, long tsMs) {

        public Transfer {
            if (fromId <= 0 || toId <= 0) {
                throw new IllegalArgumentException("账号 id 必须为正：" + fromId + " -> " + toId);
            }
            if (fromId == toId) {
                throw new IllegalArgumentException("转移的两端不能是同一账号：" + fromId);
            }
            if (resourceType == null || resourceType.isBlank()) {
                throw new IllegalArgumentException("resourceType 不能为空");
            }
            if (amount <= 0) {
                throw new IllegalArgumentException("amount 必须为正：" + amount);
            }
        }
    }

    /** 可疑结构的种类。 */
    public enum Kind {
        /** 多来源汇聚到一个账号。 */
        CONVERGENCE,
        /** 强连通分量（转账成环）。 */
        CYCLE,
        /** 同一对账号短时间高频。 */
        BURST
    }

    /**
     * 一个可疑团伙。
     *
     * @param kind   种类
     * @param ids    涉及的账号（升序、不可变）
     * @param weight 权重（汇聚 = 流入总量；环路 = 环路内转移总量；高频 = 窗口内次数）
     * @param detail 给人看的理由
     */
    public record Group(Kind kind, Set<Long> ids, long weight, String detail) {
    }

    /**
     * 阈值配置。
     *
     * @param convergenceMinSources 汇聚至少需要的不同来源数
     * @param convergenceMinAmount  汇聚至少需要的流入总量（0 = 不设下限）
     * @param burstWindowSeconds    高频判定的时间窗（秒）
     * @param burstMinTransfers     窗口内至少多少次转移才算高频
     */
    public record Settings(int convergenceMinSources, long convergenceMinAmount,
                           int burstWindowSeconds, int burstMinTransfers) {

        public Settings {
            if (convergenceMinSources < 2) {
                throw new IllegalArgumentException("convergenceMinSources 至少为 2：" + convergenceMinSources);
            }
            if (convergenceMinAmount < 0) {
                throw new IllegalArgumentException("convergenceMinAmount 不能为负：" + convergenceMinAmount);
            }
            if (burstWindowSeconds <= 0) {
                throw new IllegalArgumentException("burstWindowSeconds 必须为正：" + burstWindowSeconds);
            }
            if (burstMinTransfers < 2) {
                throw new IllegalArgumentException("burstMinTransfers 至少为 2：" + burstMinTransfers);
            }
        }

        /** 默认：3 个来源、不限金额；10 分钟窗口内 5 次。 */
        public static Settings defaults() {
            return new Settings(3, 0, 600, 5);
        }
    }

    private ResourceFlowGraphAnalyzer() {
    }

    /**
     * 分析。
     *
     * @param transfers 转移边（可空）
     * @param settings  阈值
     * @return 可疑团伙，按权重降序、同权重按种类与最小 id 稳定排序
     */
    public static List<Group> analyze(List<Transfer> transfers, Settings settings) {
        if (transfers == null || transfers.isEmpty()) {
            return List.of();
        }
        java.util.Objects.requireNonNull(settings, "settings");
        List<Group> groups = new ArrayList<>();
        groups.addAll(convergence(transfers, settings));
        groups.addAll(cycles(transfers));
        groups.addAll(bursts(transfers, settings));
        groups.sort(Comparator.comparingLong(Group::weight).reversed()
                .thenComparing(group -> group.kind().name())
                .thenComparing(group -> group.ids().iterator().next()));
        return List.copyOf(groups);
    }

    /** 多来源汇聚：每个转入账号统计不同来源数与流入总量。 */
    private static List<Group> convergence(List<Transfer> transfers, Settings settings) {
        Map<Long, Map<Long, Long>> sourcesBySink = new HashMap<>();
        for (Transfer transfer : transfers) {
            sourcesBySink.computeIfAbsent(transfer.toId(), k -> new HashMap<>())
                    .merge(transfer.fromId(), transfer.amount(), Long::sum);
        }
        List<Group> groups = new ArrayList<>();
        sourcesBySink.forEach((sink, sources) -> {
            long total = sources.values().stream().mapToLong(Long::longValue).sum();
            if (sources.size() >= settings.convergenceMinSources()
                    && total >= settings.convergenceMinAmount()) {
                TreeSet<Long> ids = new TreeSet<>(sources.keySet());
                ids.add(sink);
                groups.add(new Group(Kind.CONVERGENCE, java.util.Collections.unmodifiableSet(ids), total,
                        sources.size() + " 个来源汇聚到 " + sink + "，共 " + total));
            }
        });
        return groups;
    }

    /**
     * 环路：Kosaraju 求强连通分量（迭代实现，避免大图递归过深）。
     * 分量里至少两个账号才算成环。
     */
    private static List<Group> cycles(List<Transfer> transfers) {
        Map<Long, Set<Long>> out = new HashMap<>();
        Map<Long, Set<Long>> in = new HashMap<>();
        Set<Long> nodes = new HashSet<>();
        for (Transfer transfer : transfers) {
            nodes.add(transfer.fromId());
            nodes.add(transfer.toId());
            out.computeIfAbsent(transfer.fromId(), k -> new LinkedHashSet<>()).add(transfer.toId());
            in.computeIfAbsent(transfer.toId(), k -> new LinkedHashSet<>()).add(transfer.fromId());
        }

        // 第一遍：正图后序。
        Set<Long> visited = new HashSet<>();
        Deque<Long> order = new ArrayDeque<>();
        for (Long start : sorted(nodes)) {
            if (!visited.add(start)) {
                continue;
            }
            Deque<long[]> stack = new ArrayDeque<>();
            stack.push(new long[]{start, 0});
            while (!stack.isEmpty()) {
                long[] frame = stack.peek();
                long node = frame[0];
                List<Long> targets = new ArrayList<>(out.getOrDefault(node, Set.of()));
                targets.sort(Long::compare);
                boolean descended = false;
                while (frame[1] < targets.size()) {
                    long next = targets.get((int) frame[1]++);
                    if (visited.add(next)) {
                        stack.push(new long[]{next, 0});
                        descended = true;
                        break;
                    }
                }
                if (!descended) {
                    stack.pop();
                    order.push(node);
                }
            }
        }

        // 第二遍：反图上按后序逆序（order 的 pop 顺序）收集分量。
        Set<Long> assigned = new HashSet<>();
        List<Group> groups = new ArrayList<>();
        while (!order.isEmpty()) {
            long start = order.pop();
            if (!assigned.add(start)) {
                continue;
            }
            TreeSet<Long> component = new TreeSet<>();
            Deque<Long> stack = new ArrayDeque<>();
            stack.push(start);
            component.add(start);
            while (!stack.isEmpty()) {
                long node = stack.pop();
                for (Long from : in.getOrDefault(node, Set.of())) {
                    if (assigned.add(from)) {
                        component.add(from);
                        stack.push(from);
                    }
                }
            }
            if (component.size() >= 2) {
                groups.add(new Group(Kind.CYCLE, java.util.Collections.unmodifiableSet(component),
                        cycleWeight(component, transfers),
                        component.size() + " 个账号之间存在环路转账"));
            }
        }
        return groups;
    }

    /** 环内（两端都在分量里）的转移总量。 */
    private static long cycleWeight(Set<Long> component, List<Transfer> transfers) {
        long total = 0;
        for (Transfer transfer : transfers) {
            if (component.contains(transfer.fromId()) && component.contains(transfer.toId())) {
                total += transfer.amount();
            }
        }
        return total;
    }

    /** 同一对账号在滑动窗口内的最大转移次数。 */
    private static List<Group> bursts(List<Transfer> transfers, Settings settings) {
        Map<Long, Map<Long, List<Long>>> timesByPair = new HashMap<>();
        Map<Long, Map<Long, Long>> amountByPair = new HashMap<>();
        for (Transfer transfer : transfers) {
            timesByPair.computeIfAbsent(transfer.fromId(), k -> new HashMap<>())
                    .computeIfAbsent(transfer.toId(), k -> new ArrayList<>())
                    .add(transfer.tsMs());
            amountByPair.computeIfAbsent(transfer.fromId(), k -> new HashMap<>())
                    .merge(transfer.toId(), transfer.amount(), Long::sum);
        }
        long windowMs = settings.burstWindowSeconds() * 1000L;
        List<Group> groups = new ArrayList<>();
        timesByPair.forEach((from, targets) -> targets.forEach((to, times) -> {
            times.sort(Long::compare);
            int best = 0;
            int left = 0;
            for (int right = 0; right < times.size(); right++) {
                while (times.get(right) - times.get(left) > windowMs) {
                    left++;
                }
                best = Math.max(best, right - left + 1);
            }
            if (best >= settings.burstMinTransfers()) {
                TreeSet<Long> ids = new TreeSet<>(List.of(from, to));
                long amount = amountByPair.get(from).get(to);
                groups.add(new Group(Kind.BURST, java.util.Collections.unmodifiableSet(ids), best,
                        from + " -> " + to + " 在 " + settings.burstWindowSeconds() + " 秒内 "
                                + best + " 次，共 " + amount));
            }
        }));
        return groups;
    }

    private static List<Long> sorted(Set<Long> nodes) {
        List<Long> list = new ArrayList<>(nodes);
        list.sort(Long::compare);
        return list;
    }
}
