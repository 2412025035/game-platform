package com.zyd.game.misc.item;

/**
 * <b>物品变更原因</b>：写进日志与变更集，用来回答「这笔是怎么来的」。
 *
 * <h2>为什么是字符串而不是数字</h2>
 * 参考实现用一整张 int 常量表，查一条日志要先反查数字含义。这里的值直接出现在
 * 日志与排障输出里，<b>可读</b>优先；跨进程契约也不需要额外维护一份数字对照表。
 *
 * <h2>格式是契约</h2>
 * 大写 + 下划线。校验在 {@link #requireValid(String)}：拼错的原因会让统计口径分裂
 * （{@code GM_GRANT} 与 {@code gmGrant} 变成两个序列），而它不会报错。
 *
 * <p><b>只增不改</b>：已有的值可能出现在历史日志与统计里。
 */
public final class ItemChangeReason {

    /** GM / 运营后台手动发放。 */
    public static final String GM_GRANT = "GM_GRANT";

    /** GM / 运营后台手动扣减。 */
    public static final String GM_REDUCE = "GM_REDUCE";

    /** 任务或活动奖励（由玩法侧发起）。 */
    public static final String ACTIVITY_REWARD = "ACTIVITY_REWARD";

    /** 消费（购买、升级等）。 */
    public static final String CONSUME = "CONSUME";

    /**
     * <b>同用户兑换</b>（扣 A 得 B，2026-12-12 加）。
     *
     * <p><b>为什么是一个新原因而不是复用 {@link #CONSUME} + {@link #ACTIVITY_REWARD}</b>：
     * 兑换的扣与发是<b>两条各自幂等的命令</b>（见 {@code UserItemExchangeService}），
     * 统计「玩家主动消费了多少」「活动发了多少」时，把兑换的两侧算进去会让两个口径都被污染。
     * 有了独立原因，兑换的两侧还能靠命令 id 的同一前缀（{@code <exchangeId>:d} /
     * {@code <exchangeId>:g}）配成一对 —— 这是「不凭空增减」唯一的可查证据。
     */
    public static final String EXCHANGE = "EXCHANGE";

    /** 系统补偿。 */
    public static final String COMPENSATION = "COMPENSATION";

    /**
     * <b>追缴 / 追扣</b>（2026-12-13 加）：Bug 多发后把东西扣回去。
     *
     * <p><b>为什么单独一个原因</b>：它是<b>唯一允许把余额扣成负数</b>的写路径
     * （欠款 / 贷款语义）。正常消耗「不够就是不够」，不能悄悄透支；
     * 追缴则必须能扣下去，否则欠款只能挂账在别处，账更乱。
     * 允许透支的判定见 {@link #allowsOverdraft(String)}。
     */
    public static final String RECLAIM = "RECLAIM";

    /**
     * 玩家<b>领取邮件附件</b>（2026-11-30 加）。
     *
     * <p><b>为什么不复用 {@link #GM_GRANT} 或 {@link #COMPENSATION}</b>：邮件领取的
     * 触发者是<b>玩家</b>而不是 GM，统计「GM 发了多少 / 玩家领了多少」时这两件事必须分开 ——
     * 混成一个原因之后，只能靠翻 {@code user_item_command.CommandId} 的前缀
     * （{@code mail:}）反推，而那是一次没写在契约里的隐式约定。
     */
    public static final String MAIL_CLAIM = "MAIL_CLAIM";

    /** 转移（转给另一个用户）。 */
    public static final String TRANSFER = "TRANSFER";

    /**
     * <b>充值发货</b>（2026-12-14 加）：支付入口经 {@code user.pay.deliver} 请求的发放。
     *
     * <p><b>为什么不复用 {@link #GM_GRANT} 或 {@link #ACTIVITY_REWARD}</b>：充值是玩家真实付费
     * 换来的资产，统计口径与客服口径都要能与「管理员发放」「活动奖励」分开；
     * 混成一个原因之后，只能靠命令 id 的 {@code pay:} 前缀反推，而那是一次没写进契约的隐式约定。
     * 命名的来源是订单（{@code pay_order}）而不是渠道：同一笔订单可能来自任何渠道。
     */
    public static final String PAYMENT = "PAYMENT";

    private ItemChangeReason() {
    }

    /**
     * 这个原因是否允许把余额扣成负数（透支）。
     *
     * <p><b>只有 {@link #RECLAIM} 允许</b>（2026-12-13 用户定案）：追缴 / 追扣是欠款语义，
     * 必须能扣下去；正常消耗（{@link #CONSUME}、{@link #EXCHANGE} 扣减侧、
     * {@link #TRANSFER} 来源侧等）持有不足就整条命令拒绝。
     *
     * <p><b>为什么不给调用方一个布尔开关</b>：那样任何一个 handler 都能顺手传 {@code true}，
     * 「只有追缴能透支」就退化成一句注释。判定绑在原因上，而原因又会进命令记录与审计流水，
     * 事后能回答「这笔负数是谁造成的」。
     */
    public static boolean allowsOverdraft(String reason) {
        return RECLAIM.equals(requireValid(reason));
    }

    /**
     * 校验原因是否合法。
     *
     * @throws IllegalArgumentException 空、含非法字符、首尾空白
     */
    public static String requireValid(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("变更原因不能为空：没有原因的变更在排障时无法归因");
        }
        if (!reason.equals(reason.trim())) {
            throw new IllegalArgumentException("变更原因首尾不能有空白：「" + reason + "」");
        }
        for (int i = 0; i < reason.length(); i++) {
            char c = reason.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
            if (!ok) {
                throw new IllegalArgumentException("变更原因只能是大写字母 / 数字 / 下划线（实际「" + reason
                        + "」）：拼错会让统计口径分裂，而它不会报错");
            }
        }
        return reason;
    }
}