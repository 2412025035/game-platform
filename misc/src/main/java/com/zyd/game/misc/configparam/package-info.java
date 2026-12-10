/**
 * <b>运营参数（{@code config_param} / {@code config_override}）的只读读取</b>。
 *
 * <p><b>职责</b>：把「导出流程写的 base」与「GM 写的临时覆盖」合并成生效值
 * （{@code 生效值 = override ?? base}），并保留来源，让调用方能回答「这个值是谁定的、什么时候到期」。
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
