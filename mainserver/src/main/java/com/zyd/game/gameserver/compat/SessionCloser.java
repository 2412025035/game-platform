package com.zyd.game.gameserver.compat;

import com.zyd.game.engine.api.session.SessionIdentifier;

/**
 * 关闭会话的<b>应用侧出口</b>：业务代码只说「关掉这条会话（原因、延迟）」，不关心是哪个引擎。
 *
 * <p><b>为什么需要它</b>：业务踢人有 8 处（登录失败、顶号、防沉迷、非法命令、假用户结束、远程任务）。
 * 而 <b>engine-api 里没有关闭会话的入口</b>（{@code Session} 只有 {@code isClosed}/{@code isWillClose}），
 * 关闭能力在运行时模块：
 * {@code GameServerEngine.getTransportManager().closeSessionAsyn(标识, reason, delayMs)}。
 * 本接口把那个入口收成业务能用的一个方法，组合根装 {@link EngineSessionCloser}。
 *
 * <p><b>语义（两边必须一致，写错就是静默丢通知）</b>：
 * <ul>
 *   <li>只接受「指向某条已注册会话」的标识。引擎按<b>编号 + 注册时间</b>匹配
 *       （{@code SessionImpl.identifierEquals}，因为编号会回收重用）；对不上就<b>什么都不做</b>，
 *       不抛异常、不打日志 —— 所以传错标识的表现是「踢不掉，也没有报错」。</li>
 *   <li>{@code delayMs} 是「多久之后开始关」，不是「等这么久再发」；关闭是异步的。</li>
 *   <li>{@code reason} 会进 {@code SessionCloseEvent} 与日志，用线上可读的短串。</li>
 * </ul>
 *
 * <p><b>退出条件</b>：engine-api 补上关闭入口后，业务直接调引擎入口，本接口与实现一起删除。
 *
 * <p><b>并发</b>：实现必须线程安全（业务从会话串行上下文、调度线程、关闭线程都会调）。
 */
public interface SessionCloser {

    /**
     * 「还没装」的哨兵：组合根安装之前被调用就抛。
     *
     * <p>字段不能是 {@code null}（会在业务里变成一条没有上下文的 NPE），也不该留一个能跑的默认实现
     * —— 那会把「组合根漏装端口」变成「踢不掉人、没有日志」。
     *
     * <p>声明在接口上是为了让用例能<b>不碰全局状态</b>地断言它的行为。
     */
    SessionCloser NOT_INSTALLED = (session, reason, delayMs) -> {
        throw new IllegalStateException("<SessionCloser> 会话关闭出口尚未安装：组合根必须在启动期调 "
                + "setSessionCloser(...)（由 UserExtension 经 UserRuntime 安装）。session=" + session);
    };

    /**
     * 异步关闭一条会话。
     *
     * @param session 目标会话（{@code User} 也算 —— 它实现了两套 {@code SessionIdentifier}）
     * @param reason  关闭原因（线上可读的短串，例如 {@code login_fail}）
     * @param delayMs 延迟多少毫秒开始关；{@code 0} 表示立即
     */
    void closeSessionAsyn(SessionIdentifier session, String reason, int delayMs);
}
