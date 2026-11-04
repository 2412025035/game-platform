package com.zyd.game.misc.warzone.publish;

import java.util.Objects;

import com.zyd.game.misc.warzone.WarZoneRule;

/**
 * 「这个周期要不要发版本」的<b>三态</b>结论。
 *
 * <p><b>为什么必须是三态，而不是「有规则 / null」</b>（2026-11-04 用户确认的业务口径）：
 * <ul>
 *   <li><b>不是每一期都要发版本</b>：可能采用循环时间类（一个版本跨多期生效），也可能<b>下一期就不开了</b> ——
 *       这两种都是<b>合法</b>状态，不该告警；</li>
 *   <li>而「该开却没有配置」是<b>缺陷</b>，过了准备截止必须告警。</li>
 * </ul>
 * 用一个 {@code null} 同时表示这两件事，调度器就只能二选一：要么把「不开」报成故障（噪声，
 * 而且会把真故障淹掉），要么把「缺配置」当成正常（到生效时刻才发现，来不及处理）。
 * 三态把这个区分放在类型上，调用方不写分支就编译不过。
 *
 * <p><b>并发</b>：不可变，可跨线程传递。
 */
public sealed interface RuleLookup {

    /** 该周期要发版本，规则在这里。 */
    record Found(WarZoneRule rule) implements RuleLookup {

        public Found {
            Objects.requireNonNull(rule, "rule");
        }
    }

    /**
     * 该周期<b>不开</b>（合法的「没有」）。
     *
     * <p>典型来源：活动表里没有这一期、循环时间类已由既有版本覆盖、运营明确停了一期。
     * 调度侧记 {@code NOT_SCHEDULED}，<b>不进告警</b>。
     *
     * @param reason 人可读的原因（会进 {@code TickReport}，便于回答「为什么这一期没发」）
     */
    record NotScheduled(String reason) implements RuleLookup {

        public NotScheduled {
            Objects.requireNonNull(reason, "reason");
        }
    }

    /**
     * 该周期<b>应当</b>发版本，但规则取不到（配置缺失 / 读取失败）。
     *
     * <p>调度侧记 {@code NO_RULE}；过了准备截止会进 {@link TickReport#alerts()}。
     * 与 {@link NotScheduled} 的区别只有一个：这里意味着「有人该去补配置」。
     */
    record Missing(String reason) implements RuleLookup {

        public Missing {
            Objects.requireNonNull(reason, "reason");
        }
    }

    static RuleLookup found(WarZoneRule rule) {
        return new Found(rule);
    }

    static RuleLookup notScheduled(String reason) {
        return new NotScheduled(reason);
    }

    static RuleLookup missing(String reason) {
        return new Missing(reason);
    }
}
