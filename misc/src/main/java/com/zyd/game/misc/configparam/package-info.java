/**
 * <b>运营参数（{@code config_param} / {@code config_override}）的只读读取</b>。
 *
 * <p><b>状态（2026-12-10 定稿，待实现）：本包与这两张表要退场。</b>
 * GM 可改的通用配置按 <b>ENV / BIZ 两类 Scope</b> 收进一张 {@code app_config}：
 * ENV 在进程启动期读（可能要重启）、BIZ 周期刷新；读侧不再有「{@code override ?? base}」的合并。
 * 分层、硬边界（哪些项<b>不能</b>进库）、{@code ValueType} 与版本行轮询的定稿见
 * {@code game-platform/docs/reference/config-strategy.md} §9.3 —— 那是唯一出处。
 * <p><b>因此：不要再往本包加东西。</b>要加「GM 可改的配置」，等 {@code app_config} 落地后按 Scope 加。
 *
 * <p><b>职责</b>：把「导出流程或 GM 一键发布写的 base」与「GM 写的覆盖」合并成生效值
 * （{@code 生效值 = override ?? base}），并保留来源，让调用方能回答「这个值是谁定的、改了多久」。
 *
 * <p><b>依赖方向</b>：只依赖 {@code com.zyd.game.jdbc}（数据层）。<b>不</b>依赖
 * {@code config-export}（写侧工具）—— 读侧不读描述符、不需要 POI 与 gson；
 * 写侧也<b>不</b>依赖本包，两边唯一的共同点就是 {@code db/schema/11-platform_config.schema.sql} 里的表结构。
 *
 * <p><b>边界</b>：
 * <ul>
 * <li>本包<b>只读</b>。写 base 的是导出流程（离线生成增量 SQL）或 GM 的一键发布
 * （{@code configparam.publish} 的 {@code ConfigParamBaseWriter}，2026-12-09 加）；
 * 写覆盖的是 GM 的接口；</li>
 * <li>不做缓存（理由见 {@link com.zyd.game.misc.configparam.ConfigParamStore}）；</li>
 * <li>不开事务（游戏服规则：读一律不开事务）。</li>
 * </ul>
 *
 * <p><b>环境隔离</b>：每个实例绑定一个环境（{@code Env}），没有「读所有环境」的入口 ——
 * 那会让 dev 的值被 prod 读到，而这种错误在日志里看起来完全正常。
 */
package com.zyd.game.misc.configparam;
