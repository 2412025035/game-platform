/**
 * <b>按用户投递的跨进程任务</b>（RPC04 的第一条链路，2026-11-23 起）。
 *
 * <p><b>定位</b>：把「对某个用户做一件事」从<b>进程内</b>（{@code UserTaskDispatch}：actor → 会话 lane）
 * 扩到<b>跨进程</b>。设计见 {@code game-platform/docs/plans/done/rpc04-task-contract-design-2026-11-23.md}。
 *
 * <p><b>契约面（本包）只做三件事</b>：
 * <ul>
 *   <li>{@code UserCallContract} —— 操作名与载荷形状（{@code @PeerContract}）；</li>
 *   <li>{@code KickOutCodec} —— 手写二进制编解码（线格式就是这段代码，改它必须改版本号）；</li>
 *   <li>{@code RequestIdDedup} —— {@code requestId} 去重表（容量 64 FIFO）：占位 → 执行 → 记录结论，
 *       重试重放<b>第一次的结论</b>（成功或不在线），只有仍在执行中才回 {@code DUPLICATE}；
 *       记录同时绑定<b>请求内容的指纹</b>，同一 {@code requestId} 配了不同内容回 {@code REQUEST_ID_CONFLICT}
 *       （不执行、不重放）。</li>
 * </ul>
 *
 * <p><b>不在这里做的事</b>（否则本包会变成业务模块）：谁处理、怎么路由、踢人怎么实现 ——
 * 那些在 {@code mainserver} 的处理器与路由策略里。
 *
 * <p><b>投递语义</b>：<b>at-most-once + requestId 幂等重试</b>。超时只说明「没拿到应答」，
 * 不说明「没执行」；重试必须复用同一个 {@code requestId}。执行抛异常时记
 * {@code EXECUTION_FAILED}（结果未知，不自动重放）。持久化（重启不丢）待定，当前实现不承诺。
 *
 * <p><b>拒绝语义</b>：用户不在目标进程 → {@code REJECTED reason=USER_OFFLINE}；
 * 路由解析不出目标 → {@code REJECTED reason=NO_ROUTE}。两种都必须显式，不能静默成功。
 */
package com.zyd.game.rpc.usercall;
