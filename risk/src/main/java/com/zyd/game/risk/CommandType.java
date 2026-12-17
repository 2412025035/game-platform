package com.zyd.game.risk;

/**
 * <b>指令类型</b>：按「对游戏状态做了什么」做粗分类，全服指令共用这一套。
 *
 * <h2>为什么粗，而不是按业务模块分</h2>
 * 分类的目的只有两个：<b>决定门禁</b>与<b>决定限频</b>。做到「联盟」「邮件」这种业务粒度，
 * 每加一个玩法就要回来改枚举，枚举会成为所有业务模块的公共依赖点。
 * 这里只按<b>风险语义</b>分六类，业务再细的差异写进 {@link CommandClass#tags()}，
 * 只用于分析与埋点，<b>不参与门禁</b>。
 *
 * <h2>判定顺序（从上到下，先匹配先算）</h2>
 * <ol>
 *   <li>{@link #SESSION}：登录/认证/心跳/登出，状态未建立，不适用玩家级风控；</li>
 *   <li>{@link #ADMIN}：后台指令，走自己的鉴权；</li>
 *   <li>{@link #VALUE}：产生、移动或发放「有价值的东西」；</li>
 *   <li>{@link #SOCIAL}：跨玩家的沟通与组织关系；</li>
 *   <li>{@link #GAMEPLAY}：玩法推进与资源产出；</li>
 *   <li>{@link #READ}：纯查询，无副作用。</li>
 * </ol>
 */
public enum CommandType {

    /**
     * 会话类：登录、重连、实名认证、心跳、登出。
     *
     * <p>此时玩家状态还没建立（或正在拆除），限频与门禁都不适用；登录入口的限流由登录服自己做。
     */
    SESSION(GatePolicy.NEVER, false),

    /**
     * 纯查询：看面板、拉列表、查战报。无副作用，不限频也不门禁。
     */
    READ(GatePolicy.NEVER, false),

    /**
     * 玩法推进与资源产出：出征、建造、训练、科技、采集、扫田、铺路。
     *
     * <p><b>只限频、不门禁</b>：这是玩家真正在玩的部分，任何档位都不能拦，
     * 最多让脚本操作变慢（L2 令牌桶）。
     */
    GAMEPLAY(GatePolicy.NEVER, true),

    /**
     * 价值变动：玩家交易、账号间转移、联盟仓库、市场、邮件领取、活动奖励、充值发货。
     *
     * <p><b>这是羊号喂养与工作室套利的主通道</b>：L3 起门禁（拒绝并回错误码），
     * L2 时限频。奖励与转移在门禁上同档，分析时再用 {@link CommandClass#tags()} 区分。
     */
    VALUE(GatePolicy.GATE_AT_RESTRICT, true),

    /**
     * 社交：聊天、联盟创建/加入、好友、发邮件。
     *
     * <p>L2 限频；L4（挑战）起门禁，主要防刷屏与批量建盟。
     */
    SOCIAL(GatePolicy.GATE_AT_CHALLENGE, true),

    /**
     * 后台/GM：走独立鉴权，不参与玩家风控。
     */
    ADMIN(GatePolicy.NEVER, false);

    /** 该类指令的默认门禁策略。 */
    public enum GatePolicy {
        /** 永不门禁。 */
        NEVER,
        /** L3（限功能）起门禁。 */
        GATE_AT_RESTRICT,
        /** L4（挑战）起门禁。 */
        GATE_AT_CHALLENGE
    }

    private final GatePolicy gatePolicy;
    private final boolean throttled;

    CommandType(GatePolicy gatePolicy, boolean throttled) {
        this.gatePolicy = gatePolicy;
        this.throttled = throttled;
    }

    /** 默认门禁策略。 */
    public GatePolicy gatePolicy() {
        return gatePolicy;
    }

    /** 该类指令是否参与 L2 限频。 */
    public boolean throttled() {
        return throttled;
    }
}
