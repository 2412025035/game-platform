/**
 * <b>用户记录（登录流水 / 在线时长 / 关服排空 / 失败重试）</b>：从 {@code user} 包拆出来的第一组「写库相关」功能。
 *
 * <p><b>职责</b>：
 * <ul>
 *   <li>{@code UserOnlineRecord} + {@code UserOnlineRecordDAO} + {@code AccountOnlineRecordDAO}：
 *       日在线秒数（用户表与账号表两张表各一份）、跨日切换作业。跨日作业按 userId 逐用户派发到
 *       {@code UserActorRuntime}，不挤在一条通道上（见 {@code UserSerialDispatch}）。</li>
 *   <li>{@code UserLoginRecord} + {@code UserLoginRecordDAO}：登录流水（含「今天是否已登录过」判定）。</li>
 *   <li>{@code UserLogWriter}：把记录交给异步写库设施（{@code DbAsynWriterManager}）的薄封装。</li>
 *   <li>{@code UserOnlineSaveRetryQueue}：写库失败的<b>有界</b>重试队列（次数 / 容量 / 冷却三条上限）。</li>
 *   <li>{@code UserDrainOnShutdown}：关服排空的判定器（谁被保存了、谁失败了、超时后谁没被处理）。</li>
 *   <li>{@code UserMonitorLogType} / {@code UserMonitorLogBean} / {@code UserMonitorHandle_Login|Logout}：
 *       历史遗留的监控日志类型表。<b>当前在 {@code game-platform/} 内零外部引用</b>，只有枚举自己实例化两个 handler；
 *       保留是因为删掉要连带改表结构与线上报表口径，属于「外部工程的遗留」，不是本次拆分引入的。</li>
 * </ul>
 *
 * <p><b>为什么能单独成包（A 方案：直接公开核心成员）</b>：这一组的调用方全在 {@code user} 包
 * （{@code UserHandler} / {@code UserManager} / {@code UserService} / {@code UserResponses} /
 * {@code AbstractLoginRegistrar} / {@code UserRuntime}），而它们原本都是包内可见。
 * 拆分时按 A 方案<b>把两侧真正被跨包用到的成员改成 {@code public}</b>，代价是公开面变大：
 * <ul>
 *   <li>{@code user} 侧公开：{@code UserImpl}、{@code UserHandler}、{@code UserSerialDispatch#post}、
 *       {@code UserData#getUserData}；</li>
 *   <li>本包侧公开：{@code UserDrainOnShutdown}（含 {@code UserFlusher} / {@code Result#describe}）、
 *       {@code UserOnlineSaveRetryQueue}（含 {@code SHUTDOWN_RETRY_DEADLINE_MS} /
 *       {@code retryPendingAll} / {@code pendingUsers}）、{@code UserLoginRecord#hasLoginAtTheDayWithMark}、
 *       {@code UserLoginRecordDAO.UserLoginRecordBean}、{@code UserOnlineRecordDAO.OnlineRecord}、
 *       {@code UserLogWriter}、{@code UserMonitorHandle_Login|Logout}、{@code UserMonitorLogBean}。</li>
 * </ul>
 * 判据是「编译通过 + 197 条用例全绿」，不是「公开面看起来干净」—— 只公开用得上的那些，
 * 不为了美观把整个类的方法都放开。另一半（B 方案：在 {@code user} 包留门面、包内只传数据）
 * 会让每次调用多一层转发，且 {@code UserImpl} 这种「返回自身给调用方改」的用法没法只传数据，故未采用。
 *
 * <p><b>边界</b>：本包<b>不决定「什么时候保存」</b>（那是 {@code UserHandler} 的登录/注销时机、
 * {@code UserManager} 的关服时机），只负责「怎么保存、失败了怎么办」。
 * 反过来不要在 {@code user} 包里直接写 SQL 或拼表名 —— 表结构只在本包的 DAO 里出现。
 *
 * <p><b>并发</b>：{@code UserOnlineRecord} 的跨日作业与在线秒数累加靠 Actor 串行（同一 userId 落在同一个
 * {@code UserActor}），{@code UserOnlineSaveRetryQueue} 内部用显式锁保护队列与冷却时间戳
 * （模块约定禁用 {@code synchronized}）。{@code UserDrainOnShutdown} 无状态，只在关服单线程上被调用一次。
 *
 * <p><b>可丢 / 不可丢</b>：在线秒数与登录流水属于<b>可丢</b>（丢了少算一次统计）；
 * 用户数据（{@code UserData}）属于<b>不可丢</b>，它的保存路径不在本包，见 {@code UserHandler#onUserLogout}。
 */
package com.zyd.game.gameserver.user.record;
