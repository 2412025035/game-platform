package com.zyd.game.windowbench.fleet;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 逐档位扫描后给出的<b>承载量结论</b>。
 * <p>
 * 这是整个压测工程最终要交出的东西：不是一堆数字，而是"这个服能承载多少玩家"，
 * 以及"要调什么参数才能承载更多"。它把若干轮 {@link FleetRun} 变成一句话的结论。
 *
 * <h2>判定方法（这是口径，不是拍脑袋）</h2>
 * <ol>
 *   <li>把一个档位判定为<b>干净</b>的条件是：全部玩家登录成功、没有超时、没有断连、
 *       没有协议错、没有玩家掉队（见 {@link FleetRun#isClean()}）；</li>
 *   <li><b>实测边界</b> = 最大的干净档位；<b>崩溃起点</b> = 最小的不干净档位；</li>
 *   <li><b>建议承载量</b> = 实测边界 × 安全系数（默认 0.7）。
 *       为什么要打折：实测边界是"某一次、某个数据量、某个在线分布下"的量，
 *       而线上会有活动高峰、批量登录、以及还没长出来的数据；</li>
 *   <li>如果<b>一个干净档位都没有</b>，结论是"连最小档位都撑不住"，
 *       这时不该谈承载量，而要先查瓶颈（很可能是配置或代码问题，不是容量问题）。</li>
 * </ol>
 *
 * <h2>为什么用"是否干净"而不是"吞吐拐点"作为主判据</h2>
 * 吞吐拐点很难自动判定：它取决于数据量、连接分布、GC 时机，同一档位跑两次能差 20%。
 * 而"有没有超时/掉线"是二值的、可复现的、且直接对应玩家能不能玩 ——
 * 承不住的时候玩家体验是"点不动"，不是"慢一点"。所以主判据用二值的那个，
 * 吞吐与延迟用来解释"为什么"。
 */
public final class CapacityReport {

    /**
     * 安全系数：建议承载量 = 实测边界 × 该系数。
     */
    public static final double DEFAULT_SAFETY_FACTOR = 0.7;

    private final List<FleetRun> runs;
    private final double safetyFactor;
    private final int declaredOnlineLimit;

    public CapacityReport(List<FleetRun> runs) {
        this(runs, DEFAULT_SAFETY_FACTOR, 0);
    }

    public CapacityReport(List<FleetRun> runs, double safetyFactor) {
        this(runs, safetyFactor, 0);
    }

    /**
     * @param declaredOnlineLimit 服务端自己声明的在线上限（resource 库 {@code ZoneConfig.MaxOnlineCount}）；
     *                            0 表示未知（没查库）。
     */
    public CapacityReport(List<FleetRun> runs, double safetyFactor, int declaredOnlineLimit) {
        this.runs = new ArrayList<>(runs);
        this.runs.sort(java.util.Comparator.comparingInt(FleetRun::playersRequested));
        this.safetyFactor = safetyFactor;
        this.declaredOnlineLimit = declaredOnlineLimit;
    }

    /**
     * 最大的干净档位（实测边界）。没有干净档位时返回 0。
     */
    public int cleanBoundary() {
        int boundary = 0;
        for (FleetRun run : runs) {
            if (run.isClean() && run.playersRequested() > boundary) {
                boundary = run.playersRequested();
            }
        }
        return boundary;
    }

    /**
     * 最小的不干净档位（崩溃起点）。全部干净时返回 0。
     */
    public int degradationOnset() {
        for (FleetRun run : runs) {
            if (!run.isClean()) {
                return run.playersRequested();
            }
        }
        return 0;
    }

    /**
     * 建议承载量 = 实测边界 × 安全系数。
     */
    public int recommendedCapacity() {
        return (int) Math.floor(cleanBoundary() * safetyFactor);
    }

    /**
     * 是否已经把边界夹住：既有干净档位、也有不干净档位。
     * <p>
     * 没夹住的话结论是不完整的 —— 要么所有档位都干净（边界还在上面，需要继续加玩家），
     * 要么所有档位都不干净（边界在下面，需要往下收）。
     */
    public boolean boundaryIsBracketed() {
        return cleanBoundary() > 0 && degradationOnset() > 0;
    }

    /**
     * 退化起点那一轮是不是"前提没对齐"（峰值在线不足 / 时长没跑满 / 玩家中途退出），
     * 而不是服务端承载到顶。
     * <p>
     * 这两种退化的处理方式完全相反：前提问题要改脚本与业务前提（例如该业务在本服未开放），
     * 容量问题才谈窗口、配置、加机器。报告必须说清是哪一种，否则调参会调错方向。
     */
    public boolean degradationIsSetupRelated() {
        for (FleetRun run : runs) {
            if (!run.isClean()) {
                return run.setupDegraded();
            }
        }
        return false;
    }

    /** 退化起点那一轮的原因原话（超时/断连 + 前提类证据）。 */
    public String degradationReason() {
        for (FleetRun run : runs) {
            if (!run.isClean()) {
                return run.degradationSummary();
            }
        }
        return "无";
    }

    public List<FleetRun> runs() {
        return new ArrayList<>(runs);
    }

    /**
     * 渲染对比表 + 结论。
     */
    public String render() {
        StringBuilder out = new StringBuilder(4096);
        String rule = "─".repeat(96);
        out.append(rule).append('\n');
        out.append("承载量扫描结论\n");
        out.append(rule).append('\n');

        out.append(String.format(Locale.ROOT,
                "%-8s %-12s %-10s %-9s %-8s %-8s %-8s %-7s %-7s %s%n",
                "玩家数", "峰值在线", "吞吐/s", "单玩家/s", "p50ms", "p95ms", "p99ms",
                "超时", "断连", "判定"));
        for (FleetRun run : runs) {
            LatencyHistogram latency = run.latency();
            out.append(String.format(Locale.ROOT,
                    "%-8d %-12d %-10.1f %-9.2f %-8.3f %-8.3f %-8.3f %-7d %-7d %s%n",
                    run.playersRequested(), run.peakConnectedPlayers(),
                    run.throughput(), run.requestsPerPlayerPerSecond(),
                    latency.percentileMicros(0.50) / 1000.0,
                    latency.percentileMicros(0.95) / 1000.0,
                    latency.percentileMicros(0.99) / 1000.0,
                    run.metrics().timeouts(), run.metrics().disconnects(),
                    run.verdictCode()));
        }
        out.append('\n');

        out.append("实测边界（最大的干净档位）  : ")
                .append(cleanBoundary() > 0 ? cleanBoundary() + " 个玩家" : "无（最小档位就不干净）").append('\n');
        out.append("退化起点（最小的不干净档位）: ")
                .append(degradationOnset() > 0 ? degradationOnset() + " 个玩家" : "无（全部档位都干净）").append('\n');
        out.append(String.format(Locale.ROOT, "建议承载量（边界 × %.0f%%）    : %s%n",
                safetyFactor * 100,
                cleanBoundary() > 0
                        ? recommendedCapacity() + " 个玩家"
                        : "无（没有干净档位，先解决结论里列出的问题，别把 0 当承载量）"));
        out.append('\n');

        out.append("结论：").append(verdict()).append('\n');
        String comparison = compareWithDeclaredLimit();
        if (!comparison.isEmpty()) {
            out.append(comparison).append('\n');
        }
        out.append(rule).append('\n');
        return out.toString();
    }

    /**
     * 把实测和"服务端自己声明的在线上限"放在一起 —— 这一个对比能定性整件事。
     * <p>
     * 为什么必须做这个对比：单独一句"实测 480"是不可判断的。480 算好还是差，
     * 取决于这台服原本打算承载多少。有了 {@code MaxOnlineCount} 才能说清下一步该做什么：
     * <ul>
     *   <li>实测明显低于上限 → 还没压到配置闸门，瓶颈在别处（或压测端先到顶），
     *       这时候去调窗口/调配置都没有依据；</li>
     *   <li>实测贴着上限 → 压到的是<b>配置闸门</b>而不是性能瓶颈。
     *       继续加窗口不会涨，该动的是配置；</li>
     *   <li>实测高于上限 → 配置偏保守，可以考虑上调。</li>
     * </ul>
     */
    public String compareWithDeclaredLimit() {
        if (declaredOnlineLimit <= 0 || cleanBoundary() <= 0) {
            return "";
        }
        int boundary = cleanBoundary();
        double ratio = (double) boundary / declaredOnlineLimit;
        StringBuilder sb = new StringBuilder();
        sb.append("与配置对照：服务端声明的在线上限 ").append(declaredOnlineLimit)
                .append("，实测边界 ").append(boundary)
                .append(String.format(Locale.ROOT, "（%.0f%%）%n", ratio * 100));
        if (ratio < 0.8) {
            sb.append("  → 实测明显低于配置上限：瓶颈不在配置闸门。")
                    .append("先确认压测端没有先到顶（看“峰值在线”是否达到配置的玩家数），")
                    .append("再往上加档位；不要盲目加大配置。\n");
        } else if (ratio <= 1.2) {
            sb.append("  → 实测已经贴着配置上限：压到的是配置闸门，不是性能瓶颈。")
                    .append("继续加窗口/加机器都不会涨，该动的是 MaxOnlineCount。\n");
        } else {
            sb.append("  → 实测高于配置上限：配置偏保守（或服务端没按 MaxOnlineCount 拒绝），")
                    .append("可以评估上调。\n");
        }
        return sb.toString();
    }

    /**
     * 声明的在线上限（0 = 未知）。
     */
    public int declaredOnlineLimit() {
        return declaredOnlineLimit;
    }

    /**
     * 一句话结论 + 下一步动作。要能直接被人拿去决定"改不改、改哪"。
     */
    public String verdict() {
        if (runs.isEmpty()) {
            return "没有可用的档位数据。";
        }
        if (cleanBoundary() == 0) {
            return "连最小的档位（" + runs.get(0).playersRequested() + " 个玩家）都不干净 —— "
                    + "这不像是容量问题，先查这几项：目标地址/zoneId 是否正确、"
                    + "账号是否与上一轮重复（会被服务端当成已在线而拒绝）、"
                    + "服务端该 cmd 是否已注册（脚本依赖的业务是否已开放）、"
                    + "以及服务端本身是否在报错。"
                    + (degradationIsSetupRelated()
                            ? " 本轮退化已确认属前提问题：" + degradationReason() + "。" : "");
        }
        StringBuilder sb = new StringBuilder();
        sb.append("实测能稳定承载 ").append(cleanBoundary()).append(" 个玩家");
        if (!boundaryIsBracketed()) {
            if (degradationOnset() == 0) {
                sb.append("，但全部档位都干净，边界还在上面 —— 继续加倍玩家数测，直到出现 DEGRADED。");
            }
        } else {
            sb.append("，在 ").append(degradationOnset()).append(" 个玩家时开始退化（")
                    .append(degradationReason()).append("）。");
            if (degradationIsSetupRelated()) {
                sb.append("注意：这一档的退化含前提问题（峰值在线不足 / 时长没跑满 / 玩家中途退出），")
                        .append("不是服务端承载到顶 —— 先对齐脚本与业务前提再重测，")
                        .append("此时的\"实测边界\"只反映已跑通的范围。");
            }
            sb.append("建议把线上承载规划定在 ").append(recommendedCapacity())
                    .append(" 个玩家以内（边界打 ").append((int) (safetyFactor * 100))
                    .append("% 的余量）。");
        }
        if (cleanBoundary() == runs.get(runs.size() - 1).playersRequested()) {
            sb.append(" 注意：还应该再往上测一档，确认边界就在这附近而不是远在上方。");
        }
        return sb.toString();
    }

    /**
     * 写入历史表的一行：这次扫描的关键结论，便于跨时间对比"改了参数之后承载力有没有变好"。
     */
    public String historyLine(long epochSecond) {
        return String.join("\t",
                String.valueOf(epochSecond),
                String.valueOf(cleanBoundary()),
                String.valueOf(degradationOnset()),
                String.valueOf(recommendedCapacity()),
                String.valueOf(runs.size()),
                runs.isEmpty() ? "" : runs.get(0).config().script(),
                runs.isEmpty() ? "" : runs.get(0).config().targetUri());
    }

    public static String historyHeader() {
        return String.join("\t", "时间戳", "实测边界", "退化起点", "建议承载量", "档位数", "脚本", "目标");
    }
}
