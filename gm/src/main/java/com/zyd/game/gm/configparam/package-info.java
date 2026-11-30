/**
 * <b>运营参数的管理端</b>（{@code /api/gm/config-params}）：看 base 与覆盖、设覆盖、撤销覆盖。
 *
 * <p><b>依赖方向</b>：只依赖 {@code misc} 的两个包 ——
 * {@code misc.configparam}（读，合并 base 与覆盖）与 {@code misc.configparam.publish}（写覆盖）。
 * GM <b>不直连玩家库、也不写 base</b>：base 归导出流程（{@code config-export} 的
 * {@code ParamPublishMain}）。两个写者各管一张表，是「我导了库怎么没生效」的结构性答案。
 *
 * <p><b>三条边界</b>：
 * <ul>
 * <li>写要过 {@code gm.params.hotfix-keys} 白名单；白名单为空 = 一个都不许改（默认安全）；</li>
 * <li>撤销<b>不看</b>白名单：撤销只会让参数回到 base，风险是负的；</li>
 * <li>到期时刻必填（可缺省 24 小时）且不超过 30 天 —— 「永不到期」正是这一列要防的事。</li>
 * </ul>
 *
 * <p><b>未启用时接口不存在</b>：{@code gm.params.enabled=false}（默认）时不注册控制器，
 * 访问得到 404。那表示「这个部署没开参数管理」，不是路径写错。
 */
package com.zyd.game.gm.configparam;
