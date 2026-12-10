/**
 * 用户域：在线表、离线缓存、登录 / 注销链路、在线记录、用户 job 会话管理。
 *
 * <p><b>定位</b>：业务核心，<b>不是对外 API</b> —— 包外只通过 {@code UserService}（门面）与
 * {@code User}/{@code UserImpl}（类型）打交道。新代码若需要「用户状态」，先看 {@code UserService}
 * 有没有现成入口，不要直接抓 {@code UserManager}。
 *
 * <p><b>注意</b>：2026-11-10 拆分后，本包仍有相当一部分类型是包内可见（{@code UserData}、
 * {@code UserPropBuilder}、{@code UserResponses} 的部分成员等）；已经搬到子包的六个功能各自
 * 公开了被跨包用到的成员，<b>公开面是按「调用方真的用到」给的</b>，不要因为「看起来不整齐」去补公开。
 *
 * <p><b>依赖方向</b>（实测 import 图）：本包依赖
 * {@code config / constant / counter / define / event / event.user / event.zone / id / log / redis / rmi / scheduler / util / zone}。
 * 其中 {@code zone} 与 {@code event} 是<b>双向</b>的（{@code Zone} 要摘用户、本包要 post 事件），
 * JPMS 允许同模块内的包环，但新增跨包调用时要想清楚「谁是状态所有者」。
 *
 * <p><b>两类状态，两条生命周期</b>（这是本包最容易搞错的地方）：
 * <ul>
 *   <li>在线表 {@link com.zyd.game.gameserver.user.cache.OnlineUserRegistry}：只放「当前登录着」的用户，
 *       登记用 {@code putIfAbsent}（同一 userId 不能在线两次），<b>摘除必须按值</b> ——
 *       迟到的旧会话关闭不能抹掉新会话；</li>
 *   <li>离线缓存 {@link com.zyd.game.gameserver.user.cache.OfflineUserCache}：只放「已下线、可复用」的用户，
 *       过期与容量挤出会<b>销毁</b>对象，显式 {@code remove}（换机器复用）<b>不</b>销毁。</li>
 * </ul>
 *
 * <p><b>并发约定</b>：在线表靠 {@code ConcurrentHashMap}；离线缓存的互斥在缓存实例上（锁内会执行
 * 用户属性的 {@code close()}，属性实现<b>不得</b>回调 {@code UserManager}）；
 * 「同一账号并发建号」由 {@link com.zyd.game.gameserver.user.cache.TestAccountResolveCache}
 * 的单飞解析保证（{@code computeIfAbsent}），不要改回「加锁 + 重新读」。
 *
 * <p><b>使用者必须知道的边界</b>：
 * <ul>
 *   <li>会话关闭到「登出完成」不是一步：先摘在线表，再标离线、放回离线缓存。中间重登会拿到
 *       {@code 2055}「用户正在登出中」；</li>
 *   <li>在线记录的保存<b>滞后于</b>在线表清零（实测 8–143ms），且回读要走主库；</li>
 *   <li>细节与实测数字见 {@code mainserver/docs/lifecycle-and-concurrency.md}。</li>
 * </ul>
 *
 * <p><b>拆分进度（2026-11-10）</b>：本包原 85 个文件，按「叶子功能先走」的顺序拆子包，
 * 当前根目录剩 32 个文件，已拆出六个子包：
 * <ul>
 *   <li>{@code user.mark}：小号判定 + 每日登录计数（对根包只依赖公开类型 {@code User}，
 *       <b>不需要</b>公开核心类）；</li>
 *   <li>{@code user.record}（13 个）：日在线秒数 / 登录流水 / 关服排空 / 有界重试队列 / 监控日志类型；</li>
 *   <li>{@code user.addiction}（5 个）：防沉迷判定与踢人调度（<b>入口保留、不实现</b>）；</li>
 *   <li>{@code user.cache}（6 个）：在线注册表 / 离线对象缓存与其销毁出口 / 测试账号解析；</li>
 *   <li>{@code user.login}（10 个）：登录参数 / 注册驱动 / 注册主体 / 会话附加对象
 *       （假人注册与 userjob 的 job 会话标识已于 2026-11-16 删除）；</li>
 *   <li>{@code user.job}（5 个）：本地用户作业与登录位置的 Redis 辅助。</li>
 * </ul>
 * 依赖方向是单向的：{@code job -> login -> record/cache/addiction -> 根包}，<b>没有反向边</b>。
 * 同时删掉两个零引用类：{@code LocalUserSerializableJob4Test}（测试用 job，无人构造）、
 * {@code UserStateDAO}（Redis 用户状态读写，零调用方）。
 *
 * <p><b>口径已经定为 A（直接公开核心成员）</b>（2026-11-10 用户拍板）。代价与判据：
 * <ul>
 *   <li>代价：{@code UserImpl} / {@code UserHandler} / {@code UserManager} / {@code UserResponses}
 *       与各记录类、{@code UserData#getUserData}、{@code UserSerialDispatch#post}
 *       都被提升为 {@code public} —— 也就是「谁能驱动 UserHandler」不再由包边界保证；</li>
 *   <li>为什么不选 B（每个子包定义窄接口 + 本包提供适配实现）：{@code UserImpl} 的用法是
 *       「返回自身给调用方改」（{@code user.setXxx(...)} 之后继续用同一个对象），
 *       只传数据就得在每个调用点复制状态，改动面比公开成员大得多；</li>
 *   <li>判据是<b>编译通过 + 197 条用例全绿</b>，不是「公开面看起来干净」。
 *       只公开被跨包真正用到的成员，不为了整齐把整个类的方法都放开。</li>
 * </ul>
 * <b>不要</b>把已拆出的子包再拆回去，也不要在根包里新建「什么都能干」的工具类 —— 根包剩下的
 * 是「用户对象本身 + 登录/注销/踢人的编排 + 门面」，这三件事本来就该在一起。
 */
package com.zyd.game.gameserver.user;
