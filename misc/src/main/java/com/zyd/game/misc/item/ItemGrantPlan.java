package com.zyd.game.misc.item;

/**
 * <b>一次发放的计算结果</b>：应发多少、实发多少、溢出多少、溢出去了哪里。
 *
 * <p><b>为什么要把这四个数都留下</b>：玩家问「我领了 100 怎么只到账 20」时，
 * 客服必须能回答。只记录「实发 20」，这条咨询就只能靠猜；把「应发 / 实发 / 溢出 / 去向」
 * 都留下，答案就在数据里。这也是 {@link ItemOverflowPolicy} 每种策略都必须被记录的原因。
 *
 * <p><b>字段口径</b>：
 * <ul>
 *   <li>{@code granted}：真正进入持有量的数量（可能为 0）；</li>
 *   <li>{@code overflow}：因上限没能进入持有量的数量（= requested - granted）；</li>
 *   <li>{@code policy}：这条定义声明的溢出策略（本次<b>是否触发</b>看 {@link #hasOverflow()}）；</li>
 *   <li>{@code mailed}：转邮件/临时箱的数量（仅 MAIL 且触发时 &gt; 0）；</li>
 *   <li>{@code converted} / {@code convertedRemainder}：折算出的物品与**没能凑够一份**的余数
 *       （仅 CONVERT 且触发时非空/&gt;0）；余数按截断处理，且必须记录 —— 否则玩家会看到
 *       「溢出 15，折算 1 个，剩下的 5 去哪了」；</li>
 *   <li>{@code rejected} / {@code rejectReason}：整笔拒收（仅 REJECT 且触发，或定义已停用）。</li>
 * </ul>
 *
 * @param type              类型
 * @param defineId          定义 id
 * @param requested         应发数量
 * @param granted           实发（进入持有量）数量
 * @param overflow          溢出数量
 * @param policy            定义声明的溢出策略
 * @param mailed            转邮件数量
 * @param converted         折算得到的物品（可为 {@code null}）
 * @param convertedRemainder 折算余数（凑不满一份的部分，按截断丢弃）
 * @param rejected          是否整笔拒收
 * @param rejectReason      拒收原因（{@code null} = 没有拒收）
 */
public record ItemGrantPlan(
        ItemType type,
        int defineId,
        long requested,
        long granted,
        long overflow,
        ItemOverflowPolicy policy,
        long mailed,
        Item converted,
        long convertedRemainder,
        boolean rejected,
        String rejectReason) {

    public ItemGrantPlan {
        if (requested <= 0) {
            throw new IllegalArgumentException("应发数量必须为正：" + requested);
        }
        if (granted < 0 || overflow < 0 || mailed < 0 || convertedRemainder < 0) {
            throw new IllegalArgumentException("数量字段不能为负：granted=" + granted
                    + " overflow=" + overflow + " mailed=" + mailed + " remainder=" + convertedRemainder);
        }
        if (granted + overflow != requested) {
            // 这条不变量保证「应发 = 实发 + 溢出」，任何一处算错都会在这里炸，
            // 而不是变成「账上少了一点但没人知道少在哪」。
            throw new IllegalArgumentException("应发必须等于实发 + 溢出：requested=" + requested
                    + " granted=" + granted + " overflow=" + overflow);
        }
    }

    /** 本次是否真的触发了溢出处理。 */
    public boolean hasOverflow() {
        return overflow > 0;
    }

    /** 是否一件都没发（拒收，或上限已满且策略是截断/折算）。 */
    public boolean nothingGranted() {
        return granted == 0;
    }

    /** 一行摘要（日志 / 上报用）。 */
    public String summary() {
        StringBuilder text = new StringBuilder(type.storageName()).append(':').append(defineId)
                .append(" requested=").append(requested)
                .append(" granted=").append(granted)
                .append(" overflow=").append(overflow)
                .append(" policy=").append(policy.configName());
        if (mailed > 0) {
            text.append(" mailed=").append(mailed);
        }
        if (converted != null) {
            text.append(" converted=").append(converted.summary());
        }
        if (convertedRemainder > 0) {
            text.append(" remainder=").append(convertedRemainder);
        }
        if (rejected) {
            text.append(" rejected=").append(rejectReason);
        }
        return text.toString();
    }
}
