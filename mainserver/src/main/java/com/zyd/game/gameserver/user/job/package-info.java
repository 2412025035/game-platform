/**
 * <b>会话 Redis 辅助</b>（userjob 客户端整块已于 2026-11-16 随外部引擎路径删除；
 * {@code LocalUserJob} 一组包装类已于 2026-12-13 删除）。
 *
 * <p><b>职责（现在只剩一块）</b>：
 * {@code SessionHelper} / {@code SessionTokenRecord}：登录位置与会话 id 的 Redis 读写
 * （键名/值格式与外部实现逐字节一致，见方法注释里的「为什么不能顺手简化」）。
 *
 * <p><b>已删除（不要再加回来）</b>：
 * <ul>
 *   <li>{@code LocalUserSerializableJob} / {@code LocalUserSerializableJobGroup4LocalConsume} /
 *       {@code DefaultLocalJobConsumeService}（userjob 的序列化与本地消费链路）、
 *       {@code DefaultUserJobClientRMIRegisterFacade} / {@code UserJobClientMonitorPointsImpl}
 *       （RMI 注册与监控埋点）、{@code UserWorkerService}（worker 池扩容入口，GM 命令现在明确回「不支持」）、
 *       {@code SerializableSessionIdentifier} / {@code UserSerializableRunnable}。
 *       跨进程任务请用 {@code server-rpc} 的 gRPC 命令。</li>
 *   <li>{@code LocalUserJob} / {@code LocalUserJob4User} / {@code SimpleCannotDropLocalUserJob}：
 *       它们的「可丢 / 不可丢」标记（{@code canDrop()}）原本由外部引擎在换机 / 关会话时读取，
 *       那条消费路径删除后已无任何读取方，「不可丢」只剩命名。要在某个玩家的串行上下文里做事，
 *       用 {@code UserSerialDispatch}（{@code post} / {@code postIfStillOnline}）；
 *       投递失败怎么处理写在调用点。</li>
 * </ul>
 *
 * <p><b>边界</b>：本包<b>不决定</b>「作业该在哪个玩家的执行点上跑」（那是
 * {@code UserSerialDispatch} / {@code UserLaneDispatch}），也不管会话生命周期（{@code compat/SessionCloser}）。
 */
package com.zyd.game.gameserver.user.job;
