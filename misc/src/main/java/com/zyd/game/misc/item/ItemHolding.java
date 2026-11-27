package com.zyd.game.misc.item;

/**
 * <b>某个物品当前的持有量</b>。
 *
 * <p><b>可以为负</b>（2026-11-25 用户定案）：Bug 多发之后追扣，直接扣成负数就是
 * <b>欠款 / 贷款</b>语义。强行挡住它会让该扣的扣不掉，欠款挂到别处，账更乱。
 *
 * <p>由此带来的硬要求（读取方必须遵守）：
 * <ul>
 *   <li>{@code amount > 0} <b>不能</b>再当作「持有该物品」的判据 —— 判据是「有这一行」或
 *       {@code amount != 0}，按业务选；</li>
 *   <li>数量不能直接做数组下标、取模或当倍数用；</li>
 *   <li>负数必须<b>可解释</b>：给定一个负余额，要能列出导致它的命令（审计流水）。
 *       列不出来的负数就是缺陷。</li>
 * </ul>
 *
 * @param defineId 定义 id
 * @param amount   持有量（可为负；0 表示已清零，行可能仍在库里）
 */
public record ItemHolding(int defineId, long amount) {

    public ItemHolding {
        if (defineId <= 0) {
            throw new IllegalArgumentException("物品定义 id 必须为正：" + defineId);
        }
    }
}
