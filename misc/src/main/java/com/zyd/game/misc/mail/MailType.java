package com.zyd.game.misc.mail;

/**
 * <b>邮件类型</b>：决定「能否撤回」与「默认过期时长」，也是页面的分类维度。
 *
 * <p><b>为什么需要类型</b>：同一张 {@code user_mail} 要装下策略不同的邮件。
 * 三件事靠它区分：能不能撤回（公告撤回等于篡改）、过期多长（活动 7 天 vs 补偿 30 天）、
 * 以及 GM 页面的分类筛选与权限。没有类型时，全表只能有一个策略。
 *
 * <p><b>为什么默认过期时长写在这里而不是配置</b>：它是<b>类型语义的一部分</b>
 * （「活动邮件有效期短」），改它等于改产品定义；而「具体多久」这种运营参数才走配置。
 * 部署方仍可用 {@code expireAtMs} 显式指定单封邮件的过期时间。
 *
 * <p><b>并发</b>：枚举常量不可变。
 */
public enum MailType {

    /** 系统公告：不可撤回（撤回公告等于篡改），允许无附件。 */
    SYSTEM(30L * 24 * 60 * 60 * 1000, false),

    /** 活动奖励：可撤回（活动配错是常态），通常带附件。 */
    ACTIVITY(7L * 24 * 60 * 60 * 1000, true),

    /** 补偿：可撤回（发错了要能收回），通常带附件。 */
    COMPENSATION(30L * 24 * 60 * 60 * 1000, true);

    private final long defaultExpiryMs;
    private final boolean withdrawable;

    MailType(long defaultExpiryMs, boolean withdrawable) {
        this.defaultExpiryMs = defaultExpiryMs;
        this.withdrawable = withdrawable;
    }

    /** 未显式指定 {@code ExpireAtMs} 时，从发送时刻起算的默认有效期。 */
    public long defaultExpiryMs() {
        return defaultExpiryMs;
    }

    /**
     * 该类型的邮件能否撤回。
     *
     * <p>注意这里只是「类型层面」的判断：撤回还要求邮件<b>未领取</b>，
     * 那条由条件 UPDATE 闭合（见 {@code JdbcMailboxStore#withdraw}）。
     */
    public boolean withdrawable() {
        return withdrawable;
    }

    /** 该类型是否允许没有附件（只有系统公告允许）。 */
    public boolean allowsNoAttachments() {
        return this == SYSTEM;
    }
}
