/**
 * 运维 / 验证脚本：探针、离线 DDL、资源库初始化，以及它们共用的配置目录 / 协议帧实现。
 *
 * <p><b>定位</b>：<b>随发布件交付，但不参与启动</b>。生产环境要连真实资源库做只读核对、
 * 给新增的 {@code user_z*} 建表、把某个 {@code platform_*} 库补到当前结构，都靠这里的东西
 * 人工执行。约束是「<b>不由游戏服进程调用</b>」：没有常驻入口、{@code mainserver} 不依赖本包，
 * 每次执行都是一个人显式发起的一次进程，跑完退出。这里没有「对外 API」，
 * 改动只需要让脚本自己还能跑通。
 *
 * <p><b>内容</b>：
 * <ul>
 *   <li><b>探针</b>：{@code ServerLauncherProbe}（生产入口：启动→登录→管理→关服，判据
 *       {@code LAUNCHER_OK}）、{@code OwnEngineLoginProbe}（登录/业务流）、
 *       {@code OwnEngineBootstrapProbe}（基础设施链）、{@code ResourceDbProbe}（资源库/Redis 只读核对）；</li>
 *   <li><b>离线批处理</b>：{@code ops.ddl} 包（见其 package-info）里的 {@code DdlBatchMain}、
 *       {@code LocalResourceDbInitializer}；</li>
 *   <li><b>共用件</b>：{@code OpsEnv}（从 {@code ops.properties} 取缺省路径）、
 *       {@code OwnEngineWorkDir}（准备配置目录）、{@code LoginClient} /
 *       {@code AdminClient}（手写协议帧，探针复用）、{@code DevOwnEngineLoginExtension}。</li>
 * </ul>
 *
 * <p><b>已删除</b>：外部引擎的测试样例（{@code DevMinimalServer} / {@code DevServerObserver} /
 * {@code DevExtensionObserver} / {@code RunDevMinimalServer}）与五个外部引擎探针 ——
 * 它们装配的是外部引擎 + userjob 登录链，那条路已经不存在。
 *
 * <p><b>依赖方向</b>（实测）：只依赖 {@code log} 与 {@code user}（门面 {@code UserService}）；
 * 需要查库时直接走 {@code DbManager}（{@code user} 包内的 DAO 是包内可见，本包用不了）。
 *
 * <p><b>边界与约定</b>：
 * <ul>
 *   <li>探针不是用例：它们要真实 DB/Redis/原部署 proto，放进 {@code src/test} 会让没有外部服务的环境整批失败；</li>
 *   <li>探针的输出是「给人看的结论」，直写 stdout，并且每行带固定前缀（{@code A_LOGIN}、{@code C_ONLINE_RECORD}…）
 *       供脚本判读 —— 这不是「日志漏改」，见仓库约定里「报告出口 vs 日志出口」；</li>
 *   <li>退出码是判据：{@code 0} 通过、{@code 3} 判据不成立、{@code 2} 参数错误、{@code 1} 探针自身异常；</li>
 *   <li><b>一个 JVM 只能起一次引擎</b>（{@code AttributeKey.newInstance("session")} 名字全局唯一），
 *       所以「停掉再起」的用例必须放在一个方法里顺序执行，或另起 JVM。</li>
 *   <li><b>参数尽量少</b>：固定路径写进工作目录的 {@code ops.properties}（模板
 *       {@code ops.properties.example}），命令行只写「这一次真的不同」的参数。</li>
 * </ul>
 */
package com.zyd.game.gameserver.ops;
