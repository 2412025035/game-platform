/**
 * <b>真·游戏服配置</b>：启动期的「有序初始化链」、配置读取入口，以及通用的内容表装载机制。
 *
 * <h2>本包只放什么</h2>
 * <ul>
 *   <li>{@code ConfigInitialManager}：一份<b>有顺序</b>的 {@code ConfigInitial} 列表
 *       （工作区配置 → 内容表 → 数据库 → Redis → 调度 → 真配置缓存 → 活动配置缓存 → 异步日志）；</li>
 *   <li>{@code AppConfig}：<b>唯一的</b> {@code <KeyValueBatch>} 读取入口（不依赖任何引擎）；</li>
 *   <li>{@code ConfigCaches}：真·游戏服配置缓存（{@code CommonConfig} / {@code PackageStateConfig}）；</li>
 *   <li>{@code DbConfigInitial} / {@code MSWorkspaceConfigInitial} / {@code HeartbeatDb} /
 *       {@code ServerEngineConfig} / {@code SchedulerReloadAdapter}；</li>
 *   <li>{@code ConfigFingerprint}：配置内容指纹的公共拼装器（纯函数）；</li>
 *   <li>{@link com.zyd.game.gameserver.config.tables 子包}：<b>通用</b>内容表装载机制（清单校验 + 热更换快照）。</li>
 * </ul>
 *
 * <h2>本包不放什么（2026-11-30 拆分）</h2>
 * <ul>
 *   <li><b>物品定义/配置</b> → {@code module.item}（按物品类型分包）；</li>
 *   <li><b>玩法配置版本、运营参数</b> → {@code module.activity.config}；</li>
 *   <li><b>客户端配置握手</b> → {@code module.activity}（它比对的是玩法配置的族与版本）。</li>
 * </ul>
 * 这些是玩法/活动数据，不是游戏服基础配置。把它们留在本包会让公共配置包认识每个玩法，
 * 这正是拆分要消除的耦合。需要「一起刷 / 一起算指纹」的地方由组合根
 * （{@code AdminHandler_ReloadConfig} / {@code EngineRuntimeExtension}）把各模块拼起来。
 *
 * <p><b>为什么读配置不能走引擎</b>：这些键在第一段基础设施（资源库）就要用，
 * 而那时引擎还没起来 —— 走引擎会 NPE，且现象会被读成「引擎起不来」。
 * 语义细节（哪些子元素算键、值怎么 trim）见 {@code AppConfig} 的类注释。
 *
 * <p><b>热更</b>：真配置两张表由 {@code misc.config} 的两个缓存按 30 秒周期重读；GM 可用
 * {@code reload_config} 立即刷新（{@link com.zyd.game.gameserver.admin.AdminHandler_ReloadConfig}），
 * 它同时刷新活动配置的玩法版本。刷新状态由 {@code ConfigCaches.reloadStatus()} 与
 * {@code ActivityConfigCaches.reloadStatus()} 分别汇总，GM {@code print_info} 的
 * {@code configReload:} 与 {@code activityConfig:} 两行读的就是它们。
 * 判据：<b>轮数不涨 = 周期任务停了</b>；失败数涨 = 一直在失败（旧快照仍可读）。
 *
 * <p><b>依赖方向</b>（实测）：本包依赖 {@code db / log / redis / scheduler}；
 * {@code log} 与 {@code redis} 又反向依赖本包（前者读日志配置，后者实现 {@code ConfigInitial}）
 * —— 这是两条<b>双向边</b>，也是「初始化顺序」存在的理由。
 * 作为配置链的组合根，本包也引用各模块的配置步骤（物品的表 provider、活动配置的步骤），
 * 但只引用它们的「登记入口」，不引用业务类型。
 *
 * <p><b>必须知道的边界</b>：
 * <ul>
 *   <li><b>顺序不能改</b>：插入新步骤要么放到末尾，要么明确它依赖谁、谁依赖它；改顺序的失败表现是
 *       「某一步拿到 null 然后 NPE」，报错点离真正原因很远；</li>
 *   <li><b>缺键不是都有默认值</b>：有的键缺失直接 NPE / {@code NumberFormatException}
 *       （{@code OfflineUserCacheSize}、{@code OfflineUserCacheExpiredTimeMS} 就是这样，
 *       {@code UserManager} 静态初始化直接 {@code parseLong}），所以测试样例模板里必须显式给；</li>
 *   <li><b>加密相关的能力默认关闭</b>（仓库约定）：传输 TLS / mTLS / AEAD 不写配置块就是明文；
 *       但一旦配了就必须生效，缺证书路径要<b>启动期失败</b>并指名端点与键，不能静默退回明文。</li>
 * </ul>
 */
package com.zyd.game.gameserver.config;
