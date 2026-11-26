package com.zyd.game.misc.item;

/**
 * <b>溢出规则</b>：达到上限后怎么处理，以及折算到哪里。
 *
 * <p><b>为什么把「策略 + 目标 + 比例」打包成一个类型</b>：这三者必须一起校验 ——
 * {@code convert} 没有目标就没法折算，给了目标却没有比例又不知道该换多少。
 * 分成三个字段挂在 {@link ItemDefine} 上，就会出现「目标有值但策略是 clamp」这种
 * 看起来配了、实际不生效的配置；打包之后，非法组合在<b>构造时</b>就报错。
 *
 * <p><b>默认值</b>：{@link ItemOverflowPolicy#CLAMP}，不依赖邮件系统。
 *
 * @param policy 策略
 * @param target 折算目标（仅 {@code convert} 使用；其它策略必须是 {@code null}）
 * @param ratio  折算比例：多少个溢出换 1 个目标（仅 {@code convert} 使用且必须 &gt; 0）
 */
public record ItemOverflowRule(ItemOverflowPolicy policy, ItemRef target, long ratio) {

    /** 默认规则：截断，不折算。 */
    public static final ItemOverflowRule CLAMP = new ItemOverflowRule(ItemOverflowPolicy.CLAMP, null, 0L);

    /** 溢出转邮件。 */
    public static final ItemOverflowRule MAIL = new ItemOverflowRule(ItemOverflowPolicy.MAIL, null, 0L);

    /** 整笔拒收。 */
    public static final ItemOverflowRule REJECT = new ItemOverflowRule(ItemOverflowPolicy.REJECT, null, 0L);

    public ItemOverflowRule {
        if (policy == null) {
            throw new IllegalArgumentException("溢出策略不能为空");
        }
        if (policy == ItemOverflowPolicy.CONVERT) {
            if (target == null) {
                throw new IllegalArgumentException("溢出策略是 convert 时必须给折算目标（target=<type>.<id>）；"
                        + "没有目标就不知道该换成什么，静默按截断处理会让策划以为配了折算");
            }
            if (ratio <= 0) {
                throw new IllegalArgumentException("溢出策略是 convert 时折算比例必须为正：" + ratio);
            }
        } else if (target != null || ratio != 0L) {
            // 配了目标却没生效是最难查的一类问题：配置看起来做了折算，实际走的是截断。
            throw new IllegalArgumentException("溢出策略是 " + policy.configName()
                    + " 时不应给 target / ratio（实际 target=" + target + " ratio=" + ratio + "）");
        }
    }

    /**
     * 按策略构造（{@code convert} 之外用这个，免得手写 null）。
     *
     * @param policy 策略
     * @return 规则
     */
    public static ItemOverflowRule of(ItemOverflowPolicy policy) {
        return switch (policy) {
            case CLAMP -> CLAMP;
            case MAIL -> MAIL;
            case REJECT -> REJECT;
            case CONVERT -> throw new IllegalArgumentException("convert 需要 target 与 ratio，请用构造器");
        };
    }

    /** 本次溢出是否要额外写一次「转邮件」。 */
    public boolean needsMailbox() {
        return policy == ItemOverflowPolicy.MAIL;
    }

    /** 是否整笔拒收。 */
    public boolean rejectsWholeGrant() {
        return policy == ItemOverflowPolicy.REJECT;
    }
}
