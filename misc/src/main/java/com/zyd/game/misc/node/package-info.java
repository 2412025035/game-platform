/**
 * 统一的<b>节点目录读模型</b>:游戏服、跨服、GM、登录进程都在这一个形状里描述。
 *
 * <p><b>为什么需要统一</b>:此前有两份互不相干的目录 ——
 * 游戏服 {@code zone.config.NodeDirectory}(资源库 {@code nodeconfig},{@code int nodeId → tcp/peer 地址})
 * 与跨服 {@code warzone.placement.NodeDirectory}(运行时注册,{@code "cross-1" → host/port/generation})。
 * 两者回答的是同一类问题(「这个节点在哪、还在不在」),却各有各的类型,排查时要在两种表示之间来回翻译。
 *
 * <p><b>统一的是什么、不是什么</b>:
 * <ul>
 *   <li>统一<b>节点身份与地址的只读快照</b>({@link NodeRegistration} / {@link NodeRegistrySnapshot});</li>
 *   <li><b>不</b>统一归属语义:游戏服的区服归属是运营数据({@code ZoneUnit.NodeId},基本静态),
 *       跨服的战区承载是动态租约({@code ShardLease + generation},会切主、会迁移)。
 *       把两者做成同一种东西,一次租约抖动就会让区服换机。</li>
 * </ul>
 *
 * <p><b>依赖</b>:只用 {@code java.base},不认识 gRPC / JDBC / mainserver。适配器(从 {@code nodeconfig}
 * 的行、从 {@code CrossNodeInfo})由各自的组合根写,本包只定义共同形状与不变量。
 */
package com.zyd.game.misc.node;
