package com.zyd.game.misc.item;

/**
 * <b>达到上限后又获得该物品时怎么办</b>（由定义声明）。
 *
 * <p><b>为什么要按物品分别声明</b>：上限的语义有两类，处理方式也不同 ——
 * 「堆叠上限」是背包容量问题（东西不能丢，换个地方放），
 * 「持有上限」是经济控制（多了就该拒收/折算）。写在代码里统一处理，
 * 一定会出现「某类物品该进邮件却被丢弃」或者「该拒绝的却超发」。
 *
 * <p><b>四种策略的取舍</b>：
 *
 * <ul>
 *   <li>{@link #CLAMP}：截断到上限，溢出部分丢弃。最简单，但玩家会觉得被吞了；
 *       必须把「应发/实发/溢出」三个数都记下来，否则客服无法解释；</li>
 *   <li>{@link #MAIL}：溢出转邮件/临时箱，玩家自己清理后再领。玩家的东西不丢，
 *       代价是需要邮件系统 + 附件过期策略 + 防重复领取（以 {@code commandId} 为唯一键）；</li>
 *   <li>{@link #REJECT}：整笔拒收（一件都不发），回明确结论。适合「本来就不该无限获取」
 *       的收藏品；<b>不能让它把同一命令里的其它物品也带崩</b>；</li>
 *   <li>{@link #CONVERT}：按比例折算成另一种物品（满级经验转金币那类）。
 *       折算规则写在定义里，不写死在代码；余数按 {@link #CLAMP} 处理并记录。</li>
 * </ul>
 *
 * <p><b>默认是 {@link #CLAMP} 而不是 {@link #MAIL}</b>：邮件是外部依赖
 * （另一次写入、另一个库），没有邮件系统时配成 MAIL 会让发放静默失败。
 * 默认值必须选「不依赖外部设施」的那一个，把依赖变成显式配置。
 */
public enum ItemOverflowPolicy {

    /** 截断到上限，溢出丢弃（记录应发/实发/溢出）。 */
    CLAMP("clamp"),

    /** 溢出转邮件/临时箱。 */
    MAIL("mail"),

    /** 整笔拒收：一件都不发。 */
    REJECT("reject"),

    /** 按比例折算成目标物品；余数截断。 */
    CONVERT("convert");

    private final String configName;

    ItemOverflowPolicy(String configName) {
        this.configName = configName;
    }

    /** 配置里的写法。 */
    public String configName() {
        return configName;
    }

    /**
     * 解析配置值。
     *
     * @param text 配置写法（大小写不敏感）
     * @return 策略
     * @throws IllegalArgumentException 不认识的值；消息里列出可选值
     */
    public static ItemOverflowPolicy of(String text) {
        if (text != null) {
            String normalized = text.trim();
            for (ItemOverflowPolicy policy : values()) {
                if (policy.configName.equalsIgnoreCase(normalized)) {
                    return policy;
                }
            }
        }
        throw new IllegalArgumentException("未知的溢出策略「" + text + "」；可选值 clamp / mail / reject / convert");
    }
}
