package com.zyd.game.rpc.useritem;

import com.zyd.game.rpc.peer.contract.PeerContract;

/**
 * <b>用户物品发放契约</b>：{@code user.item.grant}（ITEM04 的写入口）。
 *
 * <p>与 {@link UserItemContract} 共用前缀 {@code user.item}，但<b>是两个接口</b>：
 * {@code PeerBindings.bind} 会把契约的每个方法都挂成一个操作，实现类必须实现全部方法；
 * 而发放只在物品写服务装配成功时才登记（没装配就登记，对端会拿到「被业务拒绝」而不是
 * 「这条操作不存在」）。拆分后两边各自登记，操作名与线格式都不变。
 *
 * <p>服务端实现放在用户所有者（游戏服）；调用方是 GM。
 *
 * <p><b>并发</b>：实现会被并发调用，必须线程安全。
 */
@PeerContract("user.item")
public interface UserItemGrantContract {

    /**
     * 给某个用户发放物品。
     *
     * <p><b>幂等</b>：{@code commandId} 是命令身份，同一条命令重试只会写一次余额，
     * 并返回<b>原结果</b>；同一个 {@code commandId} 换了载荷 → 拒绝（不允许「换内容复用身份」）。
     *
     * <p><b>为什么返回值不抛「业务拒绝」</b>：超出上限、定义不存在这类结论是<b>正常的业务结果</b>，
     * 调用方要把它显示给人看。用异常表达会让框架折成 {@code FAILED}，
     * 而 {@code FAILED} 在调用方看来是「服务端出故障、要重试」—— 两者动作相反。
     *
     * <p><b>什么时候抛</b>：只有「本进程根本没配物品库」这种<b>部署故障</b>才抛
     * （{@code PeerCallRejectedException}），因为那时连业务结论都算不出来。
     *
     * @param request 命令身份 + 目标用户 + 物品
     * @return 定案状态与业务结论；{@code outcome} 见 {@link ItemGrantReply}
     */
    ItemGrantReply grant(ItemGrantRequest request);
}
