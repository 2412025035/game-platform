/**
 * <b>运营参数的写入</b>：{@code config_override}（GM 覆盖）与 {@code config_param}（GM 一键发布 base）。
 *
 * <p><b>为什么和读侧分开两个包</b>：同 {@code warzone} 与 {@code warzone.publish} 的取舍 ——
 * 游戏服 / 跨服 / 战斗服只需要 {@link com.zyd.game.misc.configparam.ConfigParamStore}，
 * 让它们在编译期就拿不到写入能力，比靠评审盯「别调这个方法」可靠。
 *
 * <p><b>两个写入器各写一张表</b>（这是「我导了库怎么没生效」这类问题的结构性答案）：
 * <ul>
 * <li>{@link com.zyd.game.misc.configparam.publish.ConfigParamOverrideWriter} 写 {@code config_override}
 * （长期覆盖，没有到期时刻：只能显式撤销，2026-12-10 起）；</li>
 * <li>{@link com.zyd.game.misc.configparam.publish.ConfigParamBaseWriter} 写 {@code config_param}
 * 的 base（2026-12-09 加：GM 的「读一份 params.jsonl 一键发布」用它），
 * 并在<b>同一个事务</b>里写一条 {@code config_param_publish}（谁、从哪个文件、哪一批）。
 * 导出流程仍然写 base 的另一条路（离线生成增量 SQL）—— 两条路都只写变化行、都不碰 {@code config_override}。</li>
 * </ul>
 *
 * <p><b>撤销不删行</b>：覆盖表是「谁在什么时候改过什么」的记录，删行等于销毁证据；
 * 发布记录同理，只追加。
 */
package com.zyd.game.misc.configparam.publish;
