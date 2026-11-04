/**
 * 引擎门面：{@link com.zyd.game.engine.GameServerEngine}（组合根）与
 * {@link com.zyd.game.engine.Version}（引擎版本号）。
 *
 * <p>
 * <b>定位</b>：本模块唯一对外的总入口。它按
 * {@link com.zyd.game.engine.api.core.LifecycleStage} 把各层组件装配成一条命令链 ——
 * 是<b>组合根</b>：只有它同时认识所有层。
 *
 * <p>
 * <b>依赖方向</b>：本包依赖几乎所有下层包（组合根的职责）。反过来，只有为"回调"
 * 而引用本包的几个包（handler / session / transport / observer / extension / event）。
 * 因此本包参与<b>多条双向边</b>，这是<b>有意</b>的：门面包允许双向，
 * 其余包之间新增双向边必须在 {@code PackageStructureTest} 里显式登记。
 *
 * <p>
 * <b>为什么本包只有两个类</b>：2026-10-10 重排前这里有 17 个类，混了五件事 ——
 * 生命周期骨架、观察者扩展点、控制台命令、日志出口、杂项工具。拆走之后的判据是
 * <b>"门面包只放组合根与引擎身份"</b>。
 *
 * <p>
 * <b>并发约定</b>：{@code GameServerEngine} 用一把 {@code ReentrantLock}（{@code mainLock}）
 * 保护启动/关闭状态机；{@code start()} / {@code stop()} 互斥，"已启动"与"正在关闭"
 * 两个状态在同一把锁下一起判断。
 */
package com.zyd.game.engine;
