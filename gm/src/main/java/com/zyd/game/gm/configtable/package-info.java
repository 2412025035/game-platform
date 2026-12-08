/**
 * <b>内容表快照的上传与查看</b>：让运维把一份「生成好的配置表」交给 GM 收件、校验并入库。
 *
 * <h2>职责边界</h2>
 * 本包只做「收件 + 完整性校验 + 存放 + 给出执行命令」。
 * <ul>
 *   <li>完整性校验复用 {@code com.zyd.game.config.runtime.ConfigManifest}（与游戏服同一实现）；</li>
 *   <li>字段类型 / 跨表规则<b>不在这里</b>：那些由游戏服装载时做；</li>
 *   <li>不直连游戏服文件系统，也不推管理命令 —— 见 {@link com.zyd.game.gm.configtable.GmConfigTableView}。</li>
 * </ul>
 *
 * <p>默认关闭（{@code gm.config-tables.enabled=false}）：关着时接口 404，不会出现
 * 「一个能传文件的入口没人知道开没开」。
 */
package com.zyd.game.gm.configtable;
