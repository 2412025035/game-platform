/**
 * <b>历史兼容入口</b>：引擎扩展已按业务模块拆到各自包，进程扩展顺序由
 * {@code mainserver-config/extension.yaml} 统一声明。
 *
 * <p>当前分工：
 * <ul>
 *   <li>{@code user.UserExtension}：用户端口、命令 / 配置握手 / 邮箱监听器与会话关闭；</li>
 *   <li>{@code item.ItemStoreExtension}、{@code placement.PlacementExtension}、
 *       {@code mail.MailboxExtension}、{@code peer.PeerExtension}：物品、归属排空、邮箱与互调；</li>
 *   <li>{@code warzone.WarZoneExtension}、{@code crossserver.CrossServerGatewayExtension} /
 *       {@code CrossServerRouterGatewayExtension}：战区与跨服网关；</li>
 *   <li>本包仅保留已废弃的 {@code EngineRuntimeExtension} 子类，兼容尚未更新的外部扩展清单。
 *       新配置不要再使用它，也不要与 {@code UserExtension} 同时登记。</li>
 * </ul>
 *
 * <p><b>启动 / 关闭顺序</b>：yaml 列表顺序即 init 顺序，destroy 严格逆序。物品先于邮箱 / 互调，
 * 归属先于互调；关闭时先停入站与排空调度，再由物品扩展排空刷库，最后拆用户运行时。
 * 修改顺序时必须同步 {@code ServerLauncherEngineConfigTest} 的随包清单守卫与 ops 探针。
 */
package com.zyd.game.gameserver.runtime;
