package com.zyd.game.gameserver.user.login;

/**
 * 「会话关闭」的附加回调：由业务挂在会话属性上（{@code session.setPropValue(ISessionCloseListener.class, x)}），
 * 在 {@code doCloseIOSession} 里被调用一次。
 *
 * <p><b>为什么参数是 engine-api 的会话</b>：关闭清理只有一份实现
 * （{@code AbstractLoginRegistrar#doCloseIOSession}），它拿到的就是引擎会话；
 * 收别的类型就必须在调用点做一次没有等价物的转换。
 *
 * <p><b>现状</b>：本模块内没有任何实现者（{@code getPropValue} 的返回值恒为 {@code null}），
 * 也就是说这条回调目前是「留给业务接入的位置」。它保留的原因是：它是关闭时刻唯一的业务钩子，
 * 删掉再写回来要重走一遍「谁来保证只调一次」的讨论。
 *
 * <p><b>并发</b>：在会话关闭的串行路径上调用一次；实现方不需要自己加锁，但不能假设
 * 「同一个会话会被并发通知」。
 */
public interface ISessionCloseListener {

    void onSessionClose(com.zyd.game.engine.api.session.Session session, String reason);
}
