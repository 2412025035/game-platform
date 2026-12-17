package com.zyd.game.engine.api.extension.request;

import com.zyd.game.engine.api.message.cmd.CmdRequest;
import com.zyd.game.engine.api.session.Session;

/**
 * <b>请求守卫</b>：指令分发前的通用拦截点。
 *
 * <p>返回 {@code false} 表示这条请求被丢弃（守卫自己负责回包）。默认实现放行，
 * 所以没有安装守卫时行为与之前完全一致。
 *
 * <p><b>为什么放在引擎而不是业务层</b>：分发器是唯一入口，守卫只需要一个端口；
 * 具体策略（风控、白名单、封禁）留在业务侧实现，引擎不依赖任何游戏概念。
 *
 * <p><b>并发</b>：实现必须线程安全；{@code allow} 在会话串行上下文中被调用，
 * 必须是快速、无阻塞的（不能在这里做 IO 或远程调用）。
 */
@FunctionalInterface
public interface CmdRequestGuard {

    /** 放行一切（默认）。 */
    CmdRequestGuard ALLOW_ALL = (request, recipient) -> true;

    /**
     * 是否允许这条请求继续分发。
     *
     * @param request   请求（含 cmd）
     * @param recipient 发起请求的会话
     * @return {@code true} 继续；{@code false} 丢弃
     */
    boolean allow(CmdRequest request, Session recipient);
}
