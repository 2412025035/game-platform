package com.zyd.game.rpc.useritem;

import com.zyd.game.rpc.peer.contract.PeerContract;

/**
 * <b>用户物品兑换契约</b>：{@code user.item.exchange}（同用户扣 A 得 B）。
 *
 * <p>与 {@link UserItemGrantContract} 分开：两者的登记时机和请求语义不同。兑换要求调用方
 * 提供稳定的 {@code exchangeId}，且必须在目标用户的串行上下文里执行；不能像 GM 离线发放那样
 * 把扣减转成邮件。当前契约面向内部玩法/业务调用方，<b>不是 GM 审批接口</b>。
 *
 * <p><b>失败语义</b>：业务拒绝（不足、定义问题、发放上限、载荷冲突）在应答中定案；
 * 未装配、非法线格式等部署/调用方错误由互调层拒绝；超时或结果未知由框架失败表达，
 * 调用方按原单号重试，不能生成新单号。
 */
@PeerContract("user.item")
public interface UserItemExchangeContract {

    /**
     * 执行或续做一笔同用户兑换。
     *
     * @param request 单号 + 目标用户 + 扣减/发放清单
     * @return 整单与两侧结果；{@code DEDUCTED_ONLY} 表示已有扣减生效，不能静默吞掉
     */
    ItemExchangeReply exchange(ItemExchangeRequest request);
}
