package com.zyd.game.gameserver.user.item;

/**
 * <b>写结果未知</b>：这条物品命令<b>可能已经执行</b>，也可能没有。
 *
 * <h2>什么时候抛</h2>
 * <ul>
 *   <li>投递到用户 Actor 后等超时（工作可能还在跑，也可能已经跑完）；</li>
 *   <li>等待期间线程被中断；</li>
 *   <li>离线写锁在超时内没拿到（另一个写者卡住了）。</li>
 * </ul>
 *
 * <h2>调用方必须怎么处置</h2>
 * <b>按原 {@code commandId} 重查/重试</b>，<b>不要换一个 id 重发</b> —— 换了就等于换一条命令，
 * 游戏服的判重查不到记录，会重复发放。这正是设计文档里 {@code UNKNOWN} 的动作。
 *
 * <p><b>为什么不继承 {@code PeerCallRejectedException}</b>：那个会被折成 {@code REJECTED}
 * （= 确定没执行），而这里恰恰是「不知道」。普通运行时异常会被互调框架折成 {@code FAILED}，
 * GM 侧再把 {@code FAILED} 映射成 {@code UNKNOWN} —— 这条链上每一级都不能把「不知道」说成「没有」。
 */
public class ItemWriteUnknownException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ItemWriteUnknownException(String message) {
        super(message);
    }

    public ItemWriteUnknownException(String message, Throwable cause) {
        super(message, cause);
    }
}
