/**
 * <b>消费者侧三个角色的组合根</b>：游戏服（{@link WarZoneGameServerRole}）、
 * 跨服（{@link WarZoneCrossServerRole}）、GM（{@link WarZoneGmRole}）。
 *
 * <p><b>为什么需要这一层</b>：三个角色拿的是<b>同一份协议</b>，但要回答的问题相反：
 * <ul>
 *   <li>游戏服要「持续可用的本地副本」—— 所以它有缓存和刷新节拍；</li>
 *   <li>跨服要「一个固定的版本」—— 所以它一次拉取、之后拒绝任何别的版本；</li>
 *   <li>GM 要「看得见的状态」—— 所以「没发布」在这里是空值而不是异常。</li>
 * </ul>
 * 把这些差异写进各自的角色，而不是写入客户端（{@code WarZoneQueryClient}），
 * 是为了让「谁需要什么保证」在依赖图上看得出来：客户端只管一次调用的语义，
 * 角色管生命周期、缓存、节拍与日志。
 *
 * <p><b>依赖方向</b>：本包依赖 {@code misc}（领域与缓存）、{@code rpc.warzone}（协议面）、
 * {@code base-util}（结构化日志形状）。它<b>不</b>依赖 {@code store} 包 —— 消费者侧不碰数据库。
 *
 * <p><b>共同约定</b>：三个角色都<b>不</b>创建也不关闭 {@code WarZoneQueryClient} /
 * {@code WarZonePublishClient}（客户端由调用方创建/关闭，同一进程可能共用）；
 * 传输故障（{@code UNAVAILABLE} / {@code DEADLINE_EXCEEDED}）一律照常抛
 * {@code StatusRuntimeException}，<b>不</b>折成「没发布」—— 两者处置完全不同。
 *
 * <p><b>唯一的例外是 {@link WarZoneCrossServerModule}</b>：它<b>持有</b>客户端，因为它同时回答
 * 「谁创建」「钉版本失败时谁关」「关闭时先关谁」——这三件事角色本身有意不做（角色不持有连接）。
 * 跨服进程目前还不存在，所以这里只提供「装配 + 生命周期」，进程入口等进程形态定了再写。
 */
package com.zyd.game.rpc.warzone.consumer;
