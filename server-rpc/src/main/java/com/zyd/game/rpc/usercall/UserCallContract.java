package com.zyd.game.rpc.usercall;

import com.zyd.game.rpc.peer.contract.PeerContract;

/**
 * <b>按用户投递的跨进程任务契约</b>（RPC04 第一条链路）。
 *
 * <p><b>操作名</b>：由 {@code @PeerContract} 前缀 + 方法名生成（{@code user.call.kickOut}）。
 * 改前缀或方法名等于改线上操作名 —— 两端必须同时上线。
 *
 * <p><b>为什么只有踢人一个方法</b>：契约随第一个真实调用方落地（见设计草案 §5）。
 * 新增操作 = 加方法 + 加 codec；<b>不要</b>做成「通用任务类型 + 反射分派」——
 * 那样每种操作都会在运行期才暴露形状错误。
 *
 * <p><b>失败语义</b>：用户不在目标进程时，实现返回 {@link KickOutReply#userOffline()}
 * 而不是抛异常 —— 「用户不在我这」是**正常结论**，不是故障；抛异常会让调用方把它当成
 * 「对端坏了」并重试，而重试永远不会成功。
 *
 * <p><b>并发</b>：实现会被不同会话的 lane 并发调用，必须线程安全。
 */
@PeerContract("user.call")
public interface UserCallContract {

    /**
     * 把目标用户踢下线。
     *
     * @param request 目标用户 + 提示文案 + 幂等键
     * @return 是否真的踢下线；用户不在目标进程时 {@code kicked=false, reason=USER_OFFLINE}
     */
    KickOutReply kickOut(KickOutRequest request);
}
