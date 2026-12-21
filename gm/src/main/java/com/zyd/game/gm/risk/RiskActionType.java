package com.zyd.game.gm.risk;

/**
 * <b>GM 对风控实体的处置动作</b>（{@code risk_action.Action} 的取值）。
 *
 * <p>分级从轻到重：观察 → 限速 → 限制 → 挑战 → 送审 → 封禁。解除与白名单是独立动作，
 * 因为它们改变的是「以后是否还会命中」，而不是「现在惩罚多重」。
 *
 * <p>{@link #enforced} 表示该动作是否真的改变玩家体验：只有它们需要下发到游戏 /
 * 登录服；观察、送审、白名单、解封只写 GM 证据。
 */
public enum RiskActionType {

    /** 观察：只记录，不影响玩家。 */
    OBSERVE("观察", false),

    /** 限速：降低该实体的命令频率。 */
    THROTTLE("限速", true),

    /** 限制：禁止交易 / 邮件 / 部分玩法。 */
    RESTRICT("限制", true),

    /** 挑战：每次操作都要过 PoW 人机校验。 */
    CHALLENGE("强制挑战", true),

    /** 送审：交给人工进一步判断。 */
    REVIEW("送审", false),

    /** 封禁：禁止登录。 */
    BAN("封禁", true),

    /** 解封：解除封禁。 */
    UNBAN("解封", true),

    /** 加白名单。 */
    WHITELIST_ADD("加白", false),

    /** 移除白名单。 */
    WHITELIST_REMOVE("移除白名单", false),

    /** 拒绝登录 / 连接（带截止时间）。 */
    DENY_LOGIN("拒绝登录", true),

    /** 解除登录拒绝。 */
    ALLOW_LOGIN("解除拒绝", true);

    private final String label;

    private final boolean enforced;

    RiskActionType(String label, boolean enforced) {
        this.label = label;
        this.enforced = enforced;
    }

    /** 中文短名（审计与页面用）。 */
    public String label() {
        return label;
    }

    /** 是否改变玩家体验（需要下发）。 */
    public boolean enforced() {
        return enforced;
    }
}
