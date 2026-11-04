/**
 * 生命周期观察者契约：{@code ServerObserver}。我给四个钩子，覆盖"链外之前 / 之后"这两个时点。
 *
 * <p>
 * <b>定位</b>：这是"进程级生命周期"扩展点，与业务扩展 {@code Extension}（消息与业务模块）
 * 并列。它由运行时创建与调度：配置化的那个实例由 {@code ServerObserverManager} 反射创建，
 * 代码注册的通过 {@code GameServerEngine#addServerObserver} 登记。
 *
 * <p>
 * <b>为什么四个钩子是 {@code public}</b>：调用方（{@code ServerObserverManager} /
 * {@code GameServerEngine}）在运行时模块的不同包，{@code protected} 对它们不可见 ——
 * 这是拆模块的必然结果。约定：钩子由引擎调用，扩展作者只在子类里覆写。
 *
 * <p>
 * <b>并发约定</b>：四个钩子一定在 {@code GameServerEngine.mainLock} 之下被调用，因此
 * 钩子之间不会并发；但<b>不保证</b>在特定线程上（启动线程 / 关闭线程 / 命令链线程）。
 */
package com.zyd.game.engine.api.observer;