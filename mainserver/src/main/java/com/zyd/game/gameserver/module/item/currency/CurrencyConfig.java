package com.zyd.game.gameserver.module.item.currency;

/**
 * <b>一种货币的定义</b>（{@code currency.jsonl} 的一行）。
 *
 * <h2>为什么只有这几个字段</h2>
 * 只收<b>服务器会用到的</b>：主键（{@link #id()}）、认人用的名字、分类（{@link #subType()}）、
 * 上下架（{@link #using()}）、两个上限（{@link #stackLimit()} / {@link #limit()}）与
 * 超限发邮件（{@link #sendMail()}）。
 *
 * <p>产物里还有品质、显示权重、特效等级、资源路径、副本来源、描述、背景说明 ——
 * 那些是<b>客户端展示</b>用的，服务器读了也不做判断，所以不在这里出现。
 * 这不是「暂时没做」：读侧的原则是「读什么就校验什么」（archive/module-docs/reference/config-strategy-history-2026-12-29.md §14.4），
 * 多读一个字段就多一条要维护、要校验、要跟着改的规则。
 *
 * <p><b>并发</b>：不可变，可跨线程传递。
 *
 * @param id          货币 id（主键，{@code 编号}）
 * @param name        名字（{@code 名字}）；GM 与日志靠它认人，所以不允许空
 * @param subType     子类（{@code 子类}）：1 基础 / 2 经验宝物 / 3 运营
 * @param using       是否上架（{@code 上下架}）；产物里是 0 / 1
 * @param stackLimit  单格堆叠上限（{@code 堆叠上限}）；0 表示无上限
 * @param limit       持有上限（{@code 物品上限}）；0 表示无上限
 * @param sendMail    超限是否发邮件（{@code 超出上限发邮件}）；产物里是 0 / 1
 * @param iconOnly    是否只显示图标（{@code 仅显示物品图标}）；产物里缺省视为 0
 * @param overflowPolicy 溢出策略原文（{@code 溢出策略}）；空串 = 未配，按 {@code sendMail} 推断
 * @param overflowTarget 折算目标原文（{@code 折算目标}）；形如 {@code currency.1101001}，空串 = 未配
 * @param overflowRatio  折算比例（{@code 折算比例}）；多少个溢出换 1 个目标，0 = 未配
 */
public record CurrencyConfig(
        long id,
        String name,
        int subType,
        boolean using,
        int stackLimit,
        int limit,
        boolean sendMail,
        boolean iconOnly,
        String overflowPolicy,
        String overflowTarget,
        long overflowRatio) {

    public CurrencyConfig {
        // 生成代码按 schema 严格读列，产物缺列时这里会先拿到 null —— 统一成空串，
        // 让「未配」只有一种表示，解析方不必同时处理 null 与 ""。
        overflowPolicy = overflowPolicy == null ? "" : overflowPolicy.trim();
        overflowTarget = overflowTarget == null ? "" : overflowTarget.trim();
    }

    /**
     * 旧构造（只有 2026-12-11 之前那 8 列）：溢出三列按「未配」。
     *
     * <p>保留它是为了让既有用例与演算不必关心溢出列；生产装配走 {@link #from}。
     */
    public CurrencyConfig(long id, String name, int subType, boolean using, int stackLimit,
                          int limit, boolean sendMail, boolean iconOnly) {
        this(id, name, subType, using, stackLimit, limit, sendMail, iconOnly, "", "", 0L);
    }

    /** 是否显式配了溢出策略（否则由 {@code sendMail} 推断）。 */
    public boolean hasOverflowPolicy() {
        return !overflowPolicy.isEmpty();
    }

    /** 从 Luban 生成的货币行构造领域对象。生成类型只做数据承载，转换集中在这里。 */
    public static CurrencyConfig from(com.zyd.game.config.gen.item.Currency row) {
        return new CurrencyConfig(row.id, row.name, row.subType, row.isUsing != 0,
                row.stackLimit, row.limit, row.sendMail != 0, row.iconOnly != 0,
                row.overflowPolicy, row.overflowTarget, row.overflowRatio);
    }
}
