/**
 * 战区<b>发布角色</b>的运行期组件（协议面与存储之外的那一块）。
 *
 * <p><b>为什么放在 {@code server-rpc} 而不是新模块</b>（2026-11-04）：发布角色用到的三件事 ——
 * 跨进程协议（{@code com.zyd.game.rpc.warzone}）、MySQL 存储（{@code ...warzone.store}）、
 * 周期驱动（本包）—— 都是<b>同一个部署角色</b>用的，而且都只服务战区。
 * 为「一个类」再开一个模块是过度拆分（曾经这么做过，同日合并回来）。
 *
 * <p><b>本包只有节拍</b>：{@link com.zyd.game.rpc.warzone.publish.PeriodicPublishDriver} 不判断
 * 「该不该发」「发什么」——那些在 {@code misc} 的 {@code PeriodicPublisher} / {@code PublicationSchedule} 里。
 * 这样「什么时候跑」与「跑的时候做什么」可以分别测：前者用真实调度器 + 计数，后者用注入的 {@code nowMs}。
 *
 * <p><b>线程归属</b>：驱动不创建也不关闭线程池，executor 由组合根给。发布角色常驻多久、用几个线程、
 * 关服时怎么等，都属于部署；驱动只负责「取消自己的调度」。
 *
 * <p><b>进程入口</b>：{@link com.zyd.game.rpc.warzone.publish.WarZonePublishProcess} 是发布角色的
 * 常驻进程入口（读配置 → 装配 {@code WarZonePublishRole} → 等信号 → 逆序关闭），
 * 配置键表与退出码见 {@code server-rpc/README.md} 第 7 节。它只服务发布角色；
 * 游戏服 / 跨服 / GM 三个消费者角色的入口挂在各自的进程里（游戏服挂引擎扩展，GM 挂管理通道命令）。
 */
package com.zyd.game.rpc.warzone.publish;
