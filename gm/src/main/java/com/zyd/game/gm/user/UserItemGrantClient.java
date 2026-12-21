package com.zyd.game.gm.user;

import java.util.List;

/**
 * 向<b>用户所有者</b>发放物品的出口（{@code user.item.grant}）。
 *
 * <p>与 {@link UserItemClient}（只读快照）分开是刻意的：读失败可以重试、写失败会改变资产。
 * 拆成两个接口之后，「谁需要写」在注入点就能看出来，而 {@code GmItemConfig} 的
 * 「没配对端」占位实现也能分别表达两种语义。
 *
 * <h2>实现方必须区分两种失败</h2>
 * <ul>
 *   <li><b>拿到应答</b>（哪怕是被业务拒绝）：属于「已定案」，用
 *       {@link GmItemGrantView#OUTCOME_REJECTED} 返回；</li>
 *   <li><b>没拿到应答</b>（超时、连接中断）：抛 {@link UserItemUnavailableException}
 *       （原因 {@code ITEM_PEER_UNREACHABLE}）—— 上游要把它记成「未定案」，
 *       而不是「确定没执行」。</li>
 * </ul>
 * 混起来的后果是 GM 把「可能已经发出去的奖励」记成「确定没执行」，于是换一个新命令重发。
 */
public interface UserItemGrantClient {

    /**
     * 发放物品。
     *
     * <p><b>幂等</b>：{@code commandId} 是命令身份，重试必须复用它 —— 换 id 重发等于换一条命令，
     * 对端的判重查不到记录，会重复发放。
     *
     * @param commandId 命令身份（由 GM 受理时生成一次）
     * @param userId    目标用户
     * @param reason    变更原因
     * @param operator  操作员（进对端审计流水）
     * @param items     物品（至少一项）
     * @return 对端的定案结论
     * @throws UserItemUnavailableException 未配置对端、不可达、超时，或对端明确回「本进程没装配写服务」
     */
    GmItemGrantView grant(String commandId, long userId, String reason, String operator, List<GmItemCommand.Row> items);
    /**
     * 带审批冻结上下文的发放（请求 v2）。
     *
     * <p>审批通过的命令必须用它：{@code confirmation} 里是审批时冻结的定义摘要与缓存修订，
     * 游戏服在首次执行前复核，不符就拒绝执行。<b>实现方必须真正处理这个参数</b>：
     * 以前这里的默认实现直接忽略它，导致「审批时冻结、派发时复核」退化成只看摘要。
     *
     * @param commandId    命令身份
     * @param userId       目标用户
     * @param reason       变更原因
     * @param operator     操作员
     * @param items        物品
     * @param confirmation 审批冻结的上下文；{@code null} = 免审批
     * @return 对端的定案结论
     */
    GmItemGrantView grant(String commandId, long userId, String reason, String operator,
                          List<GmItemCommand.Row> items,
                          com.zyd.game.rpc.useritem.ItemGrantConfirmation confirmation);
}
