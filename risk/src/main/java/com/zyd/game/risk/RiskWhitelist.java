package com.zyd.game.risk;

import java.util.List;
import java.util.Map;

/**
 * <b>白名单</b>：一组 {@link WhitelistEntry}，按「目标类型 → 值」查询。
 *
 * <p><b>优先级约定</b>（调用方负责）：黑名单（已确认作弊） &gt; 白名单 &gt; 正常评分。
 * 也就是说白名单只能免除「限频」这类软限制，不能让一个已被确认作弊的号复活。
 *
 * <p><b>只免限制、不免采集</b>：白名单命中时 {@link ThrottleService} 跳过限频，但埋点照常记录 ——
 * 既保证压测数据可信，也防止白名单被滥用后无法追溯。
 *
 * <p><b>并发</b>：不可变，可跨线程共享；更新时整体替换引用。
 */
public final class RiskWhitelist {

    /** 空名单。 */
    public static final RiskWhitelist EMPTY = new RiskWhitelist(List.of());

    private final List<WhitelistEntry> entries;

    public RiskWhitelist(List<WhitelistEntry> entries) {
        this.entries = entries == null ? List.of() : List.copyOf(entries);
    }

    /**
     * 是否命中白名单。
     *
     * @param targets 本次请求携带的各维度值（类型 → 值）；缺的维度不参与匹配
     * @param environment 当前环境
     * @param nowMillis 当前时间（epoch 毫秒）
     */
    public boolean hit(Map<WhitelistTargetType, String> targets, String environment, long nowMillis) {
        if (entries.isEmpty() || targets == null || targets.isEmpty()) {
            return false;
        }
        for (WhitelistEntry entry : entries) {
            if (!entry.active(environment, nowMillis)) {
                continue;
            }
            if (entry.matches(targets.get(entry.targetType()))) {
                return true;
            }
        }
        return false;
    }

    /** 当前有效条目数（用例与运维排查用）。 */
    public int size() {
        return entries.size();
    }

    /** 全部条目（编码/运维展示用；不可变）。 */
    public List<WhitelistEntry> entries() {
        return entries;
    }

    /** 按内容比较：快照是值对象，两个内容相同的名单必须相等（记录类型的 equals 依赖它）。 */
    @Override
    public boolean equals(Object other) {
        return other instanceof RiskWhitelist that && entries.equals(that.entries);
    }

    @Override
    public int hashCode() {
        return entries.hashCode();
    }

    @Override
    public String toString() {
        return "RiskWhitelist" + entries;
    }
}
