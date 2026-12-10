/**
 * <b>防沉迷（在线时长判定 + 定时踢人）</b>：从 {@code user} 包拆出来的第二个叶子功能。
 *
 * <p><b>职责</b>：
 * <ul>
 *   <li>{@code UserAddictionChecker}（抽象）+ {@code HadAuthUserAddictionChecker} /
 *       {@code UnAuthUserAddictionChecker}：按「有没有实名认证」两种口径算累计在线时长，
 *       判断该不该踢。实名信息来自 {@code UserData#getIdCard()}。</li>
 *   <li>{@code UserAddictionDAO}：读写 {@code latestRecordTimeMs}（上次结算时间），
 *       踢人之后从这里接着算，避免重复累计。</li>
 *   <li>{@code UserAddictionKickOutScheduler}：{@code @Schedule(period = CHECK_PERIOD_S)} 的周期作业，
 *       遍历「在监控名单里的用户」逐个判定并踢人；{@code instance} 是全局单例，
 *       起停在 {@code UserModuleLifecycle}（{@code init()} / {@code destroy()}）。</li>
 *   <li>{@code UserAddictionKickOutType}：踢人原因枚举（体验时间不足 / 处于防沉迷时间段 / …），
 *       同时负责「延迟多久踢」「发什么通知」。</li>
 * </ul>
 *
 * <p><b>当前状态：入口保留、不实现</b>（2026-11-10 用户拍板）。两道独立开关都默认关：
 * {@code UserService#initEnableAntiAddiction} 把内存标记硬编码为 {@code false}；
 * {@code UserAddictionKickOutScheduler#isEnableAddictionManager} 读公共配置
 * {@code ENABLE_ADDICTION_MANAGER}、默认 {@code false}。所以周期作业照常触发但<b>一个人也不会踢</b>。
 * 为什么留着而不是删：产品迟早要接（政策要求），而删掉会连带丢「按实名口径分流」这条已经想清楚的设计；
 * 为什么不在启动时告警「你没配防沉迷」：那是常态而非异常，告警只会训练运维忽略日志。
 * 真要启用，两处开关都要开，且要产品先定三件事：时长口径（自然日 / 连续 24h）、
 * 哪些账号算「已实名」、踢人后的冷却与重登策略。
 *
 * <p><b>为什么能单独成包（A 方案：直接公开核心成员）</b>：本包对 {@code user} 包的依赖是
 * {@code User} / {@code UserData} / {@code UserManager} / {@code UserHandler#sessionCloser} /
 * {@code UserResponses#sendKickOut4AddictionNotify} / {@code UserConst}；反向依赖只有三处
 * （{@code UserHandler} 登录后加名单、注销时移出名单；{@code AbstractLoginRegistrar}
 * 加名单；{@code UserModuleLifecycle} 起停）。为让编译通过，把 {@code UserManager}、
 * {@code UserResponses} 两个类与 {@code UserHandler#sessionCloser}、
 * {@code UserResponses#sendKickOut4AddictionNotify} 改成 {@code public}（只放用到的那些成员）。
 *
 * <p><b>边界</b>：本包只做「该不该踢」的判定与调度，<b>不自己关会话</b> —— 关会话走
 * {@code UserHandler#sessionCloser()} 这个端口（见 {@code compat/SessionCloser}），
 * 这样换传输实现时本包不用改。
 *
 * <p><b>并发</b>：{@code UserAddictionKickOutScheduler} 的监控名单是 {@code ConcurrentHashMap}，
 * 由调度线程读、登录/注销线程写；{@code UserAddictionChecker.latestRecordTimeMs} 是 {@code volatile}
 * （调度线程写、判定读）。<b>不要</b>把名单换成普通 {@code HashMap} —— 那样在登录高峰与周期作业
 * 同时发生时会出现「名单被改坏 / 遍历抛 ConcurrentModificationException」，而两者都是偶发。
 *
 * <p><b>可丢 / 不可丢</b>：监控名单是<b>可丢</b>的（丢了这批人本轮不判定，下一轮登录会重新加回来）；
 * {@code latestRecordTimeMs} 属于<b>不可丢但可退化</b>：丢了会从「本次登录时间」重算，
 * 结果是少算而不是多算，对玩家偏宽松，可接受。
 */
package com.zyd.game.gameserver.user.addiction;
