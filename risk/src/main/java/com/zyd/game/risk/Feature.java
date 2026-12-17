package com.zyd.game.risk;

/**
 * <b>模块级功能开关</b>：被禁用时整个模块的入口统一拒绝。
 *
 * <h2>为什么与 {@link CommandType} 分开</h2>
 * {@code CommandType} 回答「这条指令的风险语义」（是否值得拦），
 * {@code Feature} 回答「这个模块现在是否被禁用」。两者正交：
 * 一条指令同时有「类型」和「所属模块」两个属性。
 *
 * <h2>为什么不在每条指令上标</h2>
 * 模块级的事实（「邮箱被禁用」）就该声明一次。逐条标注既重复，又必然漏标。
 * 真正的主门禁在模块入口（如 {@code MailboxService.claim}），分发器守卫只是兜底。
 */
public enum Feature {

    /** 玩家间交易 / 市场。 */
    TRADE,

    /** 账号 / 角色间资源转移（羊号喂养的主通道）。 */
    TRANSFER,

    /** 奖励、活动领奖、邮件领取。 */
    REWARD,

    /** 邮箱。 */
    MAIL,

    /** 联盟：创建、加入、仓库、援兵。 */
    ALLIANCE,

    /** 排行榜提交。 */
    RANKING,

    /** 充值发货。 */
    PAY
}
