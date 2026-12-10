/**
 * <b>本地用户作业与会话 Redis 辅助</b>（userjob 客户端整块已于 2026-11-16 随外部引擎路径删除）。
 *
 * <p><b>职责（现在只剩两块）</b>：
 * <ul>
 *   <li>{@code LocalUserJob}（接口）+ {@code LocalUserJob4User} / {@code SimpleCannotDropLocalUserJob}：
 *       跑在「某个用户」上下文里的作业。{@code SimpleCannotDropLocalUserJob} 是<b>不可丢</b>语义，
 *       {@code LocalUserJob4User} 是可丢的普通作业 —— 这个区分决定了关闭/换机时能不能直接扔。</li>
 *   <li>{@code SessionHelper}：登录位置与会话 id 的 Redis 读写（键名/值格式与外部实现逐字节一致，
 *       见方法注释里的「为什么不能顺手简化」）。</li>
 * </ul>
 *
 * <p><b>已删除（不要再加回来）</b>：{@code LocalUserSerializableJob} /
 * {@code LocalUserSerializableJobGroup4LocalConsume} / {@code DefaultLocalJobConsumeService}
 * （userjob 的序列化与本地消费链路）、{@code DefaultUserJobClientRMIRegisterFacade} /
 * {@code UserJobClientMonitorPointsImpl}（RMI 注册与监控埋点）、{@code UserWorkerService}
 * （worker 池扩容入口，GM 命令现在明确回「不支持」）、{@code SerializableSessionIdentifier} /
 * {@code UserSerializableRunnable}。跨进程任务请用 {@code server-rpc} 的 gRPC 命令。
 *
 * <p><b>边界</b>：本包<b>不决定</b>「作业该在哪个用户的 lane 上跑」（那是
 * {@code UserSerialDispatch} / {@code UserLaneDispatch}），也不管会话生命周期（{@code compat/SessionCloser}）。
 *
 * <p><b>可丢 / 不可丢</b>：{@code LocalUserJob4User} 可丢；{@code SimpleCannotDropLocalUserJob}
 * <b>不可丢</b> —— 它承载的是「会话已关闭但数据还没落」这类收尾动作，丢了就是数据丢失。
 * 改这里的投递逻辑前先确认你动的是哪一类。
 */
package com.zyd.game.gameserver.user.job;
