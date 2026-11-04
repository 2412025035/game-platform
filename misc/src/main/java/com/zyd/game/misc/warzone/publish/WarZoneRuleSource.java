package com.zyd.game.misc.warzone.publish;

/**
 * 周期任务用的<b>规则来源</b>：按「用途 + 周期」判断这一期要不要发、发的话用哪条规则。
 *
 * <p><b>为什么返回三态而不是「规则或 null」</b>：见 {@link RuleLookup} ——
 * 「这一期不开」是合法的（循环时间类、停开一期），「该开却没配置」才是缺陷；
 * 两者都用 null 表示时，调度器只能把其中一种判错。
 *
 * <p><b>为什么是接口而不是直接传一个规则</b>：周期任务每次 tick 都要为<b>不同周期</b>取规则
 * （今天算明天的），而规则本身来自配置存储。把「怎么取」留在实现里，调度逻辑只依赖
 * 「这一期有没有规则」这一个判断 —— 拿不到时必须是<b>可见的跳过</b>，而不是用上一周期的规则顶上
 * （那会让「改了配置」看起来像「没改」）。
 *
 * <p><b>并发</b>：实现必须线程安全（tick 可能被调度线程与手工触发同时调用）。
 */
@FunctionalInterface
public interface WarZoneRuleSource {

    /**
     * 判断该周期要不要发版本，要发的话用哪条规则。
     *
     * @return 三态结论；<b>不要返回 null</b>（返回 null 会被当成「实现写错了」并记 {@code FAILED}）
     */
    RuleLookup ruleFor(String purpose, String periodKey);
}