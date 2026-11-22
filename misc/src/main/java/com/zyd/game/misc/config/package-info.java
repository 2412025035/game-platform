/**
 * <b>配置缓存（只读快照 + 周期刷新）</b>：{@code CommonConfig} 与 {@code PackageStateConfig} 两张配置表的自有实现。
 *
 * <p><b>为什么在 {@code misc}</b>：这两张表是<b>游戏服 / 跨服 / GM 共用的配置</b>，不是某个服的私有数据。
 * 放在某个服的包里，别的角色只能复制（必然漂移）或反向依赖（依赖方向坏掉）。
 * 放在数据层（{@code data-support}）更不行 —— 那是"只做数据操作"的薄封装，不认识"配置"这个领域概念。
 *
 * <p><b>为什么这个包要 {@code requires com.zyd.game.data}</b>：数据访问复用<b>自有</b>
 * 数据层（JDBC 薄封装 + 连接池 + Redis，包 {@code com.zyd.game.jdbc}），而不是外部的
 * {@code dbconnector}（已完全退出）。这会带来 HikariCP / Jedis / slf4j 三个第三方构件 ——
 * 这是有意的取舍：{@code misc} 是游戏服 / GM / 跨服 / 战斗服共用的模块，数据访问是它们
 * 共同的能力。仍然不允许的是「引擎 / 传输 / 日志实现 / 协议库 / JDBC 驱动」，
 * {@code MiscClasspathIsolationTest} 守的就是这条。
 *
 * <p><b>关键约束：本包不持有连接</b>。连接由<b>组合根</b>给（游戏服用它自己的资源库配置建
 * {@code DriverManagerDataSource}），本包只拿到一个 {@link com.zyd.game.misc.config.ConfigRowSource}。
 * 这样：
 * <ul>
 *   <li>配置解析逻辑可以<b>不依赖数据库</b>被用例覆盖（喂固定行即可，见 {@code CommonConfigCacheTest}）；</li>
 *   <li>GM 查询进程可以只引 {@code misc} 而不建连接（它不需要配置缓存时不调 {@code reload()} 就行）；</li>
 *   <li>刷新失败时"保留旧快照"这件事不会与连接生命周期纠缠。</li>
 *   <li><b>刷新本身可观测</b>：两个缓存各有 {@code rounds} / {@code failures} /
 *       {@code lastFinishedAtMS} / {@code lastFailure}（{@code status()} 一行串），
 *       由消费方（GM {@code print_info} / {@code reload_config}）读取。
 *       这是 2026-11-18 删掉 v1 热更后补的第一件事 —— 旧机制的教训是「跑没跑看不出来，于是没人敢信」。</li>
 * </ul>
 *
 * <p><b>语义必须与外部实现一致的地方</b>（改了就变成"配了没生效"，且不报错）：
 * <ul>
 *   <li>{@code getValueAsString(key)} 无默认值时，键不存在<b>抛异常</b>而不是返回 {@code null}；</li>
 *   <li>{@code getValueAsBoolean} <b>只认 {@code "true"}</b>，{@code "1"} / {@code "yes"} 都是 {@code false}；</li>
 *   <li>标签串分隔符是 {@code "#"}，多余的分隔符产生空项被忽略；</li>
 *   <li>{@code PackageStateConfig} 只有 {@code IsUsing=1} 的行进缓存；</li>
 *   <li>主键格式 {@code envId_packageId_version}（下划线）。</li>
 * </ul>
 *
 * <p><b>调度不引第三方</b>：周期刷新走本包定义的 {@link com.zyd.game.misc.config.ReloadScheduler} 端口，
 * 由组合根适配（游戏服把 {@code SchedulerManager.Schedulor} 包一层）。
 * 直接依赖现成的调度接口会把外部的 {@code utils} 引进公共层，破坏「公共层不认识引擎/角色」的边界。
 *
 * <p><b>失效条件</b>：外部构件彻底退出后，{@code mainserver} 里那条
 * {@code LegacyConstantParityTest} 与本包无关（它比的是常量），无需改动；
 * 但 {@code HeartbeatDbManager}（心跳库选择）仍在外部构件里 —— 它返回外部的 {@code Db}，
 * 且被外部的 {@code KuRMIFacade} 消费，所以它<b>不能</b>在这里重实现，要等 RMI 那一层退出。
 */
package com.zyd.game.misc.config;
