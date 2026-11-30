/**
 * <b>运营参数覆盖的写入（{@code config_override}）</b>：只给 GM 的组合根引用。
 *
 * <p><b>为什么和读侧分开两个包</b>：同 {@code warzone} 与 {@code warzone.publish} 的取舍 ——
 * 游戏服 / 跨服 / 战斗服只需要 {@link com.zyd.game.misc.configparam.ConfigParamStore}，
 * 让它们在编译期就拿不到写覆盖的能力，比靠评审盯「别调这个方法」可靠。
 *
 * <p><b>它不写 base</b>：{@code config_param} 归导出流程（{@code config-export} 的
 * {@code ParamPublishMain} 生成增量 SQL）。两个写者各管一张表 —— 这是
 * 「我导了库怎么没生效」这类问题的结构性答案，不是分工习惯。
 *
 * <p><b>撤销不删行</b>：覆盖表是「谁在什么时候改过什么」的记录，删行等于销毁证据。
 */
package com.zyd.game.misc.configparam.publish;
