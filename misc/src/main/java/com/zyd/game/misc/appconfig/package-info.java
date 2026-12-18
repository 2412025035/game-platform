/**
 * <b>GM 可改的「通用配置」</b>：{@code app_config}（一张表，两类 {@code Scope}）。
 *
 * <h2>两类配置，一个载体</h2>
 * <ul>
 * <li>{@link com.zyd.game.misc.appconfig.AppConfigEntry.Scope#ENV} —— <b>环境配置</b>
 *     （DEBUG 日志级别、慢查询阈值、采样率）：<b>启动期读一次</b>，改了要么走热更桥、要么重启；</li>
 * <li>{@link com.zyd.game.misc.appconfig.AppConfigEntry.Scope#BIZ} —— <b>业务通用配置</b>
 *     （活动开关、倍率、刷库间隔）：<b>周期刷新</b>（30 秒）+ GM 通知即时刷新。</li>
 * </ul>
 * 两类同表是因为结构一样、差别只在生效方式；拆两张表只会多一个「这个键该放哪张」的判断点。
 * 分层与硬边界的<b>唯一出处</b>是 {@code game-platform/docs/reference/config-strategy.md} §9.3。
 *
 * <h2>三件被刻意删掉的东西</h2>
 * <ul>
 * <li><b>没有「覆盖层」</b>：上一个设计是 {@code 生效值 = override ?? base}，两层合并带来的
 *     「新 base 被旧覆盖遮住」「同一个键两条覆盖靠时间分辨」等问题，现在在结构上不存在了。
 *     谁改的直接写在行上（{@code UpdatedBy} / {@code Reason}）。</li>
 * <li><b>没有到期时刻</b>：覆盖自己不会消失，「到期了」与「撤销了」在日志里看不出区别。
 *     现在只有两种状态：存在 / 不存在。</li>
 * <li><b>没有「连库前要用」的项</b>：日志初始级别、连接串、口令、超时、端口一律不进这张表 ——
 *     库挂了连这些配置都读不到，而它们恰恰是应对故障的。</li>
 * </ul>
 *
 * <h2>为什么有版本行</h2>
 * {@link com.zyd.game.misc.appconfig.AppConfigStore#version()} 只读 {@code app_config_version}
 * 的一行，消费方「读版本 → 变了才拉全量」。除了省 IO，更重要是排障：
 * GM 应答带版本号、游戏服回报自己读到的版本号，对不上就是没刷到。
 *
 * <p><b>写侧只给 GM 的组合根引用</b>：游戏服只需要 {@code AppConfigStore}，
 * 让它在编译期就拿不到写能力（同 {@code warzone} 与 {@code warzone.publish} 的取舍）。
 */
package com.zyd.game.misc.appconfig;
