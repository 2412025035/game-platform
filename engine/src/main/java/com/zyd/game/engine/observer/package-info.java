/**
 * 服务器生命周期观察者（运行时侧）：登记与调度。
 *
 * <p>
 * <b>内容</b>：
 * <ul>
 * <li>{@link com.zyd.game.engine.observer.ServerObserverManager} —— 登记与调度：
 * 反射创建配置里的那个（{@code engine.yaml} 的 {@code serverObserver.className}，
 * 一个引擎实例最多一个）<b>并且</b>接受代码注册的多个
 * （{@code GameServerEngine.addServerObserver}）。</li>
 * </ul>
 *
 * <p>
 * <b>契约侧已搬到 engine-api</b>：观察者本体 {@code ServerObserver} 在
 * {@code com.zyd.game.engine.api.observer} —— 它由 {@code engine.yaml} 里的类名指向子类，
 * 子类属于业务方代码，所以必须对"只依赖契约层"的消费方可见。
 * 随之而来的一处<b>可见性变化</b>：四个钩子从 {@code protected} 放宽到 {@code public}
 * （调用方 {@code ServerObserverManager} 与本类不同包，{@code protected} 对它不可见）——
 * 覆写它们时子类也必须声明为 {@code public}。
 *
 * <p>
 * <b>这里曾经有两个扩展点，2026-10-12 合并成一个</b>：过去 {@code ServerObserver}
 * （配置化、链内钩子）与 {@code MixServerListener} + {@code MixServerListenerGroup}
 * （代码注册、链外钩子）并列，读代码的人要自己发现"它们其实是一件事"。
 * 现在三个类（{@code MixServerListener} / {@code MixServerListenerGroup} /
 * {@code DefaultServerObserver}）已删除 ——
 * {@code DefaultServerObserver} 能删掉是因为钩子有了空实现，"没配"就是"不登记"。
 * <b>改名/合并的代价（消费方必须知道）</b>：{@code GameServerEngine.addMixServerListener}
 * 已改名为 {@code addServerObserver}。
 *
 * <p>
 * <b>依赖方向</b>：{@code observer -> core}（{@code ServerObserverManager} 是
 * {@link com.zyd.game.engine.api.core.Command}）、{@code -> log}、{@code -> 门面包}
 * （只用于 {@code ServerObserverManager} 构造时接收引擎引用）、{@code -> api.observer}。
 * 反向只有门面包持有本包类型。
 */
package com.zyd.game.engine.observer;
