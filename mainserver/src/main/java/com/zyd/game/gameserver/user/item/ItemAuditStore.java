package com.zyd.game.gameserver.user.item;

import java.util.List;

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
}
