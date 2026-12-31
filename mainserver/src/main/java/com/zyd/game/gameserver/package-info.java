/**
 * 游戏服组合根（{@code com.zyd.game:mainserver} 的包根）。
 *
 * <h2>定位</h2>
 * 这里放的是「新建一个游戏服会照抄」的基础设施：配置装载、常量、日志出口、定时调度、监控上报、
 * DAO、Redis、ID 生成、计数器、对象存储、热更、事件总线、在线用户与区服管理，以及
 * <b>游戏服内的玩法命令入口与通用玩法模块装配</b>（如 {@code module.room}、{@code module.match}、
 * {@code game.doudizhu}）。<b>不放玩法纯规则与跨进程可复用的 {@code GameHandler} 插件</b>
 * （它们在 {@code misc} 与 {@code games/doudizhu-room}，经 {@code GamePlugins} 注册到 {@code RoomManager}）。
 * 判据是「规则是否可跨游戏服 / 跨进程复用」，而不是「是否带玩法名字」；边界详见
 * {@code docs/plans/todo/platform-refactor-plan.md} §3 与 {@code docs/reference/development-index.md}。
 *
 * <p>本包只有两件事：入口 {@link com.zyd.game.gameserver.ServerLauncher}，
 * 以及若干 {@code My*} 适配类（把本工程的选择接到引擎的扩展点上）。真正的实现都在子包里。
 *
 * <h2>来源与迁移边界</h2>
 * 本模块是 2026-10-28 从一套外部游戏服工程里挑出「基础架构」迁入的（只取 267 个文件，
 * 全部玩法代码未迁）。完整边界与退出进度见 {@code archive/module-docs/mainserver/external-dependencies.md}。
 *
 * <h2>使用者必须知道的边界</h2>
 * <ul>
 *   <li><b>只有一个引擎</b>：{@code game-platform/engine}。{@code compat/} 是业务与引擎之间的窄端口
 *       （回包 / 关会话 / 管理应答），由组合根在启动期注入引擎实现；</li>
 *   <li><b>产物在替换完成前不可对外分发</b>：依赖了若干「没有声明许可证」的构件，
 *       而 {@code game-platform/} 整体是 AGPL-3.0 + 商业双许可。见
 *       {@code game-platform/THIRD-PARTY-LICENSES.md}；</li>
 *   <li><b>不得依赖原工程的业务包</b>。这条由 {@code MigrationBoundaryTest} 守着 ——
 *       它扫描源码树，出现就失败并指名文件:行。</li>
 * </ul>
 *
 * <h2>并发约定</h2>
 * 本包自身无状态。子包的并发约定写在各自的 {@code package-info.java} 里；
 * 统一的红线是<b>模块内禁用 {@code synchronized}</b>，需要互斥时用显式
 * {@code ReentrantLock} 并在注释里写清与哪条路径互斥。
 */
package com.zyd.game.gameserver;
