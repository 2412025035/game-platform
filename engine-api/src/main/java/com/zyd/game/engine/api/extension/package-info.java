/**
 * 业务扩展契约：{@code Extension} 与 {@code ExtensionObserver}。我要求业务方只依赖本包就能写出扩展。
 *
 * <p>
 * <b>定位</b>：业务方写一个扩展只需要本包，加上 {@code api.session} / {@code api.event} /
 * {@code api.message.cmd} 里的模型与事件。扩展管理器（{@code ExtensionManager}）与
 * 分发器（{@code CmdRequestDispatcher}）都在 engine 运行时模块。
 *
 * <p>
 * <b>并发约定</b>：{@code init()} / {@code destroy()} 由命令链按 {@code EXTENSION} 阶段顺序调用；
 * 绑定上下文（{@code setServerContext}）发生在扩展初始化之前，且只在启动线程上执行一次 ——
 * 扩展作者不要自己调用它（重复调用会让监听方法被重复登记）。
 */
package com.zyd.game.engine.api.extension;