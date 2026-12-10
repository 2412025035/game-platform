package com.zyd.game.gameserver.user.login;

/**
 * 一次登录注册所携带的<b>会话句柄</b>：把引擎会话与「登录成功后要绑上去的业务属性」分开。
 *
 * <p><b>为什么不是直接用 {@code Session}</b>：{@link LoginRegisterPlan} 与
 * {@link LocalRegisterDriver} 的签名要能表达「这是登录用的会话句柄」，而不是任意会话；
 * 而且用例可以拿它做替身，不必造一个完整会话。
 *
 * <p>历史上它还要满足外部任务会话接口的三件事；那条路径（userjob）已于 2026-11-16 退出，
 * 现在只保留本模块真正需要的两件事：
 * <ul>
 *   <li>{@link #engineSession()} —— 登录主体拿它做 {@code isWillClose} / {@code setValidated} / 回包；</li>
 *   <li>{@link #bindObject(Class, Object)} —— 注册成功后把 {@code User} 绑到会话属性上。</li>
 * </ul>
 *
 * <p><b>并发</b>：不可变（只持有会话引用）；{@code bindObject} 写的是会话自己的属性表，
 * 由会话所在 lane 的串行语义保护。
 */
public final class LoginSessionHandle {

    /** 自有引擎口径的会话：业务（{@code doRegisterLocal}）只认这个。 */
    private final com.zyd.game.engine.api.session.Session engineSession;

    public LoginSessionHandle(com.zyd.game.engine.api.session.Session session) {
        this.engineSession = java.util.Objects.requireNonNull(session, "session");
    }

    /** 按会话建句柄（保留 {@code of} 的调用形态，调用方不必知道构造细节）。 */
    public static LoginSessionHandle of(com.zyd.game.engine.api.session.Session session) {
        return new LoginSessionHandle(session);
    }

    /** 业务用的会话（{@code doRegisterLocal} 用它做 isWillClose/setValidated/回包）。 */
    com.zyd.game.engine.api.session.Session engineSession() {
        return engineSession;
    }

    /** 把业务属性绑到会话上（登录成功后绑 {@code User}）。 */
    public void bindObject(Class<?> classzz, Object object) {
        engineSession.setPropValue(classzz, object);
    }

}
