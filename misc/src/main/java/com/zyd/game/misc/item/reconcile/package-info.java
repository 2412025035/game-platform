/**
 * <b>物品写缓存崩溃窗口的只读对账工具</b>：比对 GM 受理表（{@code gm_item_command}）与
 * 游戏服物品命令/流水表（{@code user_item_command} / {@code user_item_ledger}），
 * 找出「GM 认为成功或未决、而游戏服在 write-behind 刷库前崩溃导致未落库」的命令。
 *
 * <p><b>为什么放在 {@code misc} 而不是 {@code gm} 或 {@code mainserver}</b>：
 * GM 进程不直连玩家库、游戏服不连 GM 库，两者在运行期保持进程与库隔离。
 * 对账是<b>独立的离线诊断 CLI</b>，放在 {@code misc} 可以复用 {@code data-support} 的
 * {@link com.zyd.game.jdbc.Jdbc} 与共享模型，既不引入 Spring Boot，也不打破两侧运行期边界。
 *
 * <p><b>硬边界</b>：本包<b>严格只读</b>（只执行 {@code SELECT}），绝不自动补发或改写任何表 ——
 * 崩溃窗口内的半落库状态必须结合余额、流水与业务上下文由人工确认后，
 * 再使用<b>原 {@code commandId}</b> 经 GM 重试口处理。
 */
package com.zyd.game.misc.item.reconcile;
