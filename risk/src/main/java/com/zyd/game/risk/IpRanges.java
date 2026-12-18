package com.zyd.game.risk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * <b>IP 号段表（纯计算）</b>：一组 {@link IpRange}，按「最长前缀」查询某个地址的类别。
 *
 * <h2>为什么取最长前缀而不是最先命中</h2>
 * 号段库是层层叠加的：{@code 0.0.0.0/0} 可能是普通公网兜底，
 * {@code 10.0.0.0/8} 是保留段，{@code 52.0.0.0/8} 是云厂商。同一地址会命中多条，
 * 只有最长前缀才是「最具体的那个说法」；按插入顺序取会受到导入顺序影响，
 * 表现为「同一个 IP 在不同实例上判定不同」。
 *
 * <h2>为什么排序一次、查询无锁</h2>
 * 表在启动期构建后不再变化（不可变），所以构造时按前缀长度降序排好，
 * 查询就是一次线性扫描、命中即返回。表通常几千条，登录入口每次请求一次扫描足够快；
 * 真正的大库应交给离线服务或索引化实现，而不是塞进热路径。
 *
 * <p><b>并发</b>：不可变，可跨线程共享。
 */
public final class IpRanges {

    /** 空表：任何地址都是 {@link IpRangeKind#PUBLIC}。 */
    public static final IpRanges EMPTY = new IpRanges(List.of());

    private final List<IpRange> ranges;

    public IpRanges(List<IpRange> ranges) {
        List<IpRange> sorted = new ArrayList<>();
        if (ranges != null) {
            for (IpRange range : ranges) {
                if (range != null) {
                    sorted.add(range);
                }
            }
        }
        // 最长前缀优先；同长度时按网络地址、再按类别名稳定排序，保证结果与导入顺序无关。
        sorted.sort(Comparator.comparingInt(IpRange::prefix).reversed()
                .thenComparingLong(IpRange::network)
                .thenComparing(range -> range.kind().name()));
        this.ranges = List.copyOf(sorted);
    }

    /**
     * 查询地址的类别。
     *
     * @param literal 客户端地址;无法解析时视为 {@link IpRangeKind#PUBLIC}（没有信息，不做判断）
     * @return 最具体命中的类别；没有命中为 {@link IpRangeKind#PUBLIC}
     */
    public IpRangeKind kindOf(String literal) {
        IpRange range = mostSpecific(literal);
        return range == null ? IpRangeKind.PUBLIC : range.kind();
    }

    /**
     * 最具体的命中段（含标签）。
     *
     * @param literal 客户端地址
     * @return 命中的段；无法解析或没有命中为 {@code null}
     */
    public IpRange mostSpecific(String literal) {
        Long address = IpAddress.parseIpv4(literal);
        if (address == null) {
            return null;
        }
        for (IpRange range : ranges) {
            if (range.contains(address)) {
                return range;
            }
        }
        return null;
    }

    /** 段数。 */
    public int size() {
        return ranges.size();
    }
}
