/**
 * <b>游戏服侧的 write-behind 组合根</b>：把通用刷库抽象（{@code misc.writebehind}）接到
 * 运营参数、调度器、日志与本地磁盘上。
 *
 * <p><b>三件事</b>：
 * <ul>
 *   <li>{@link GameParamsFlushSource} —— 参数来源（{@code <模块>.flushIntervalMs}）；</li>
 *   <li>{@link FlushRuntime} —— 进程级持有者，供 {@code print_info} / {@code reload_config} 查状态；</li>
 *   <li>物品模块的目标 {@code ItemFlushTarget} 在 {@code user.item} 包里（与它刷的东西放一起）。</li>
 * </ul>
 *
 * <p><b>为什么兜底文件放在工作目录</b>：它必须与「这个进程的那套库」绑在一起（换库就补错地方），
 * 而工作目录是部署方为每个进程单独指定的。文件名固定 {@code item-flush-spill.jsonl}，
 * 启动时若存在就补写 —— 补写成功才删除。
 */
package com.zyd.game.gameserver.writebehind;
