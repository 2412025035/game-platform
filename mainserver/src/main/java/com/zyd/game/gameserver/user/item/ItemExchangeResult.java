package com.zyd.game.gameserver.user.item;

import com.zyd.game.misc.item.ItemResult;

/**
 * <b>一次兑换的结论</b>：整单到哪一步 + 两侧各自的结论。
 *
 * <h2>为什么不用一个 {@link ItemResult}</h2>
 * 兑换是<b>两条独立命令</b>（扣一条、发一条），它们各有自己的结论。「扣成功、发失败」
 * 是必须被调用方看见的状态 —— 折成一个 {@code SUCCESS} 等于宣称整单完成，
 * 折成一个 {@code NOT_ENOUGH} 等于宣称什么都没写。两种折法都会让玩家资产对不上，
 * 所以这里把「到哪一步」单独表达。
 *
 * <h2>{@link #deduct()} / {@link #grant()} 什么时候为 {@code null}</h2>
 * <ul>
 *   <li>{@code null} = <b>这一步没有执行</b>（前一步已拒 / 预检已拒），不是「执行成功」；</li>
 *   <li>{@link Outcome#REJECTED} 时两侧都可能为 {@code null}（发放预检拒，扣减根本没走）。</li>
 * </ul>
 *
 * <p><b>并发</b>：不可变。
 *
 * @param outcome 整单结论
 * @param deduct  扣减那一步的结论；{@code null} = 没执行
 * @param grant   发放那一步的结论；{@code null} = 没执行
 */
public record ItemExchangeResult(Outcome outcome, ItemResult deduct, ItemResult grant) {

    /** 整单到哪一步。 */
    public enum Outcome {

        /** 扣减与发放都已完成（含「重试命中判重」——那说明两侧早就都做完了）。 */
        COMPLETE,

        /** 扣减被拒（定义问题）：<b>一个字节都没写</b>，改配置后再提交。 */
        REJECTED,

        /**
         * 持有不足：生产快照仓储的整批扣减未发布，玩家余额够了再来。
         *
         * <p>使用非原子 {@code ItemStore} 兼容实现时不能承诺「一个字节都没写」；
         * 生产路径以 {@code SnapshotItemStore.applyDeltas} 的整批语义为准。
         */
        NOT_ENOUGH,

        /**
         * <b>扣减已记账、发放没完成</b>：必须按<b>同一个 {@code exchangeId}</b> 重试。
         *
         * <p>重试只会补发，不会重复扣（扣减那一步有命令记录判重）。这个状态不该被静默吞掉：
         * 玩家已经少了东西、还没拿到东西。
         */
        DEDUCTED_ONLY
    }

    public ItemExchangeResult {
        if (outcome == null) {
            throw new IllegalArgumentException("兑换结论不能为空：没有结论的返回无法被调用方区分");
        }
    }

    /** 整单完成。 */
    public boolean complete() {
        return outcome == Outcome.COMPLETE;
    }

    /**
     * 一个字节都没写（{@link Outcome#REJECTED} / {@link Outcome#NOT_ENOUGH}）。
     *
     * <p>「没写」才允许调用方当作「这次兑换没发生过」；{@link Outcome#DEDUCTED_ONLY}
     * 绝不能这么用 —— 扣减已经生效了。
     */
    public boolean nothingWritten() {
        return outcome == Outcome.REJECTED || outcome == Outcome.NOT_ENOUGH;
    }
}