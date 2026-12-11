package com.zyd.game.gameserver.user.item;

import java.util.List;

import com.zyd.game.misc.item.ItemGrantPlan;

/**
 * <b>审计流水口</b>：只追加「这条命令改了什么」，不负责余额、也不负责判重。
 *
 * <h2>三个东西各管一件事（2026-11-26 定案）</h2>
 * <ul>
 *   <li><b>余额表</b>（{@link ItemStore} 背后的 {@code user_item}）= 现在有多少，权威；</li>
 *   <li><b>命令记录</b>（{@link ItemCommandRecordStore}）= 这条命令做过没有、结论是什么 —— <b>判重看它</b>；</li>
 *   <li><b>本接口</b>（{@code user_item_ledger}）= 这条命令改了什么 —— 只给声明审计的物品记，
 *       <b>单独保留、不汇总、不清理</b>。</li>
 * </ul>
 * 三者不一致时<b>不自动裁决</b>：以谁为准由写这段代码的人按业务判断。
 *
 * <h2>溢出记录是「只给审计物品记」的唯一例外（2026-12-11 裁决 4）</h2>
 * 声明审计的物品照旧由 {@link #record(ItemCommand)} 记；<b>溢出（截断 / 拒收 / 折算余数）
 * 必须留记录，且与物品形态无关</b> —— 形态 R 的物品（货币、道具）溢出同样要有一行，
 * 否则玩家问「该发 100 怎么只到账 20」时，数据里没有答案。所以多了两个入口：
 * {@link #record(ItemCommand, List)}（命令里本来就有审计物品，顺带带上溢出计划）与
 * {@link #recordOverflow}（命令里一个审计物品都没有，构造不出 {@link ItemCommand}）。
 *
 * <p><b>整条命令一件都没落地时不记流水</b>（{@code EXCEED_LIMIT} 那条路径）：命令记录同样不写，
 * 重放会重新求值。若此时先写一行「拒收」记录，玩家余额后来腾出空间、同一个 {@code commandId}
 * 重试成功时，那一行（唯一键幂等、不会被改写）就成了假账。
 *
 * <h2>写入顺序</h2>
 * 余额 → 命令记录 → 流水（顺序由组合根的 {@code OrderedFlushTarget} 保证）。流水写失败只是「账少一条」，
 * 不影响余额与判重。
 *
 * <p><b>并发</b>：实现必须线程安全（无状态 + 单条 SQL 即可）。
 */
public interface ItemAuditStore {

    /**
     * 追加一条命令的流水。
     *
     * @throws IllegalStateException 撞唯一键：同一条命令的流水被记录了两次
     */
    void record(ItemCommand command);

    /**
     * 批量追加（日志刷库用）：一条语句写多行。
     *
     * <p>默认实现逐条 {@link #record}；真库实现应覆盖成一条多行 INSERT。
     */
    default void recordAll(List<ItemCommand> commands) {
        if (commands == null) {
            return;
        }
        for (ItemCommand command : commands) {
            record(command);
        }
    }

    /**
     * 追加一条命令的流水，并带上本次的溢出计划。
     *
     * <p>溢出计划里可能有<b>命令里没有的形态 R 物品</b>：它们的溢出同样要成行 ——
     * 「只给审计物品记」这条规则只管余额变更，管不到「该发没发」这件事。
     *
     * <p>默认实现只 {@link #record(ItemCommand)}（忽略溢出）：用例替身不必实现它。
     *
     * @param command   命令（含实际写入的审计物品）
     * @param overflows 溢出计划（{@code hasOverflow()} 为真的那些）
     */
    default void record(ItemCommand command, List<ItemGrantPlan> overflows) {
        record(command);
    }

    /**
     * 只追加溢出记录：这条命令里<b>没有任何审计物品</b>，构造不出 {@link ItemCommand}。
     *
     * <p>调用方必须保证这条命令<b>确实生效了</b>（至少一件落地）：一件都没落地时不写流水，
     * 理由见类注释。
     *
     * <p>默认空实现：只给用例替身用，生产实现必须覆盖。
     *
     * @param commandId     命令幂等键
     * @param userId        用户
     * @param payloadDigest 命令载荷摘要（与命令记录同口径，对账时两边才对得上）
     * @param reason        变更原因
     * @param overflows     溢出计划（{@code hasOverflow()} 为真的那些）
     */
    default void recordOverflow(String commandId, long userId, String payloadDigest, String reason,
                                List<ItemGrantPlan> overflows) {
    }
}