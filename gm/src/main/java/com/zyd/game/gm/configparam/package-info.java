/**
 * <b>运营参数的管理端</b>（{@code /api/gm/config-params}）：看 base 与覆盖、设覆盖、撤销覆盖。
 *
 * <p><b>依赖方向</b>：只依赖 {@code misc} 的两个包 ——
 * {@code misc.configparam}（读，合并 base 与覆盖）与 {@code misc.configparam.publish}（写覆盖）。
 * GM <b>不直连玩家库</b>；写 base 有两条路：导出流程（{@code config-export} 的
 * {@code ParamPublishMain}）与 GM 自己的「一键发布」（{@link GmParamPublishService}，2026-12-09）。
 *
 * <p><b>状态（2026-12-10 定稿，待实现）：覆盖这一层要退场。</b>
 * `config_override` 删除、`config_param` 并入 `app_config` 的 `Scope='BIZ'`；
 * GM 可改的通用配置按 <b>ENV / BIZ</b> 两类 Scope 划分（ENV 启动期读、可能要重启；BIZ 周期刷新），
 * 定稿见 {@code game-platform/docs/reference/config-strategy.md} §9.3。
 * <p><b>因此：不要再往本包加「第三种写路径」。</b>新增的 GM 可改配置，等 {@code app_config} 落地后按 Scope 加。
 *
 * <p><b>三条边界</b>：
 * <ul>
 * <li>写覆盖要过 {@code gm.params.hotfix-keys} 白名单；白名单为空 = 一个都不许改（默认安全）；</li>
 * <li>撤销<b>不看</b>白名单：撤销只会让参数回到 base，风险是负的；</li>
 * <li>覆盖<b>长期生效、没有到期时刻</b>（2026-12-10 删掉 {@code ExpireAtMs}）：
 *     要回到 base 只能显式撤销，页面显示「写入时刻 · 已生效多久」来防「忘了撤销」。</li>
 * </ul>
 *
 * <p><b>未启用时接口不存在</b>：{@code gm.params.enabled=false}（默认）时不注册控制器，
 * 访问得到 404。那表示「这个部署没开参数管理」，不是路径写错。
 */
package com.zyd.game.gm.configparam;
