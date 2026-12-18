/**
 * <b>通用配置的管理端</b>（{@code /api/gm/app-config}）：看、改、删 {@code app_config}。
 *
 * <h2>这里管的是哪两类</h2>
 * <ul>
 * <li>{@code ENV} —— <b>环境配置</b>：DEBUG 日志级别、慢查询阈值、采样率。进程<b>启动期读一次</b>；
 *     {@code restartRequired=true} 的键改了<b>要重启</b>才生效，应答里会明说；</li>
 * <li>{@code BIZ} —— <b>业务通用配置</b>：活动开关、倍率、刷库间隔。<b>周期刷新（30 秒）</b> +
 *     GM 通知即时刷新。</li>
 * </ul>
 * 分层、硬边界（哪些项<b>不能</b>进库）、类型校验与版本行轮询的<b>唯一出处</b>是
 * {@code game-platform/docs/reference/config-strategy.md} §9.3。
 *
 * <h2>与旧 {@code configparam} 包的关系</h2>
 * 旧包管 {@code config_param} + {@code config_override} 两层（{@code override ?? base}），
 * 已定退出（2026-12-10）。本包是它的替代：<b>没有覆盖层、没有到期时刻</b>，
 * 谁的改动直接写在行上（{@code UpdatedBy} / {@code Reason}），历史在 {@code app_config_publish}。
 *
 * <p><b>因此：新增的 GM 可改配置一律走本包 + {@code Scope}，不要再往 {@code configparam} 加东西。</b>
 */
package com.zyd.game.gm.appconfig;
