package com.zyd.game.engine.api;

import com.zyd.game.protobuf.support.Message;
import com.zyd.game.engine.api.event.EventBus;
import com.zyd.game.engine.api.message.Response;
import com.zyd.game.engine.api.session.SessionIdentifier;

import java.util.Collection;

/**
 * 服务器上下文：契约层向运行时请求服务的<b>唯一</b>窄接口，由运行时模块的
 * {@code com.zyd.game.engine.GameServerEngine} 实现。
 * <p>
 * <b>我为什么要它</b>：业务扩展、消息处理器这些「消费方代码」原先直接持有
 * {@code GameServerEngine}（运行时门面），于是「只想写一个扩展」也得依赖整个运行时模块。
 * 拆 {@code engine-api} 与 {@code engine} 时我把它作为分界线 —— 消费方只认本接口，
 * 从此只依赖契约模块，不再被运行时的 Netty、配置、Actor 实现拖进来。
 * <p>
 * <b>我为什么做成一个接口、而不是几个窄角色接口</b>：我把方法集合按「消费方真正需要什么」
 * 倒推了一遍，眼下就下面这组。拆成多个会逼实现类同时实现多个、调用方同时持有多个，
 * 而依赖并没有变得更细 —— 收益为零的抽象我不加。等某组方法确实只被一类消费方使用，
 * 那时按真实用法拆才有依据。
 * <p>
 * <b>我刻意没放的东西</b>：注册子扩展、{@code GameServerEngine#shutdown} 之类。
 * 契约一旦发布就要长期兼容，「可能有用」的方法我不往里塞 —— 加进来容易，删掉要等一个大版本。
 * <p>
 * <b>并发约定</b>：实现必须线程安全；各方法的线程语义与运行时门面一致
 * （例如 {@link #sessionRequestExecutor()} 返回的执行器只入队、不阻塞）。
 * 我要求线程安全而不是「调用方自己串行化」，是因为 {@link #sendCmdPbResponse} 的调用点
 * 天然散落在多个会话的串行上下文里 —— 让调用方去串行化等于把死锁写进使用手册。
 *
 * @see SessionRequestExecutor
 */
public interface ServerContext {

	/**
	 * 发送一条扩展 Protobuf 响应给一个或多个会话。
	 * <p>
	 * 用「带序号」还是「不带序号」的响应帧由运行时按配置决定（见
	 * {@link #enableCmdPbResponseWithSeq()}）；我特意不让调用方关心帧格式 ——
	 * 帧格式是部署决策，不该散落到每个业务回包点。
	 *
	 * @param cmd          命令字（响应路由用）
	 * @param responseMsg  Protobuf 消息体
	 * @param recipients   接收会话（可多个；空集合表示不发给任何人，不报错）
	 */
	void sendCmdPbResponse(String cmd, Message responseMsg, Collection<? extends SessionIdentifier> recipients);

	/**
	 * 发送一条任意类型的响应给一个或多个会话。
	 * <p>
	 * 与 {@link #sendCmdPbResponse} 的区别：这里发的是已经构造好的 {@link Response}
	 * （心跳、管理、演示等非扩展协议），组帧由响应对象自己完成。
	 * 处理器实现（{@code MessageHandlerBase} 的子类）用它回包 —— 这些协议各有各的帧头，
	 * 我让响应对象自己组帧，而不是在上下文里按类型分支。
	 *
	 * @param response  响应对象
	 * @param recipients 接收会话（可多个）
	 */
	void sendResponse(Response response, SessionIdentifier... recipients);

	/**
	 * 上面那个可变参数版本的集合重载。我加它是为了广播场景：调用方已经有集合，不必再拆成数组。
	 *
	 * @param response  响应对象
	 * @param recipients 接收会话集合
	 */
	void sendResponse(Response response, Collection<? extends SessionIdentifier> recipients);

	/**
	 * 配置里是否声明「扩展响应带序号」。
	 * <p>
	 * 我把这件事放进上下文，是为了让「选响应类型」只在运行时发生一次：契约层的 {@code CmdUtil}
	 * 过去自己读配置、自己挑响应类型，于是它必须依赖运行时的配置类与处理器工厂 ——
	 * 一个「编解码工具」被迫认识整个运行时，这是我拆模块时最先要掐掉的依赖。
	 *
	 * @return {@code true} 表示下行响应使用带序号的帧格式
	 */
	boolean enableCmdPbResponseWithSeq();

	/**
	 * 把一个扩展实例的监听方法注册到请求分发器（扫描其 {@code @ListenCmdPbRequest} 方法）。
	 * <p>
	 * 由扩展基类在绑定服务器上下文时调用。我把它放在公开接口上而不是藏在运行时内部，
	 * 是因为子扩展需要「把自己的监听方法注册进去」，而子扩展只认得到本接口。
	 * 扩展作者<b>不要</b>直接调它 —— 重复注册会让同一个方法被调用多次，而且不会报错。
	 *
	 * @param extensionInstance 扩展实例（通常是 {@code Extension} 及其子扩展）
	 */
	void registerCmdListeners(Object extensionInstance);

	/**
	 * 本引擎的事件总线集合（订阅 / 发布用）。
	 * <p>
	 * 返回的是<b>只读视图</b>：调用方只应遍历并注册订阅者，不要尝试增删元素。
	 * 我给的是视图而不是副本，是为了让「后来注册的订阅者」也能立刻生效；
	 * 代价是这份集合的迭代器不保证看到并发注册 —— 订阅只应在启动期做。
	 *
	 * @return 事件总线集合（不为 {@code null}）
	 */
	Collection<EventBus> eventBuses();

	/**
	 * 会话串行执行器（按会话串行化请求处理）。
	 * <p>
	 * 我要它只入队、不阻塞：调用点在 IO 线程上，阻塞就等于把读和写钉死在一起 ——
	 * 这一点在 KCP 合批实验里被实测证实过（长任务阻塞读 → ACK 读不到 → 对端判丢包 → 重传放大）。
	 *
	 * @return 执行器实例（不为 {@code null}）
	 */
	SessionRequestExecutor sessionRequestExecutor();

	/**
	 * 上报「这条可靠会话已完成业务登录」。
	 *
	 * <p>
	 * <b>我为什么加这个方法</b>：{@code Session#setValidated()} 是「未验证 → 已验证」的唯一置位路径，
	 * 而它此前只有 admin 通道在调（{@code AdminMessageHandler}）—— 于是 TCP / WebSocket 会话
	 * <b>永远不会</b>被置位，而 {@code CmdPbRequestListener} 对「最后一个参数不是 {@code Session}」
	 * 的监听方法一律要求已验证。结果：业务按推荐签名写的处理方法<b>永远收不到消息</b>，
	 * 现象是「客户端所有业务消息都超时」，服务端只有一条 WARN —— 这个缺陷最难查的地方在于
	 * 失败点与报错点隔了一整个分发链，而且没有任何一条日志说「你被拒绝了」。
	 *
	 * <p>
	 * <b>签名约定（永久性质，不是历史遗留）</b>：登录请求本身在<b>未验证</b>会话上到达，
	 * 所以登录那个 cmd 的监听方法<b>必须</b>把最后一个参数写成 {@code Session}
	 * （否则这条防线会把登录请求自己拒掉）；其余业务 cmd 用 {@link SessionIdentifier}。
	 *
	 * <p>
	 * <b>它做两件事</b>：① 把这条会话置为已验证；② 若本引擎配了 UDP 端点，签发一张
	 * UDP 会话认领凭证并返回。我把两件事绑在同一个调用上，是因为分开调时「漏掉签发」或
	 * 「漏掉置位」都不会报错 —— 只会表现成「UDP 用不了」或「所有业务消息被拒」，
	 * 而且这两种现象与真实原因之间没有任何线索可循。
	 *
	 * <p>
	 * <b>调用时机</b>：业务确认登录成功之后（通常是登录处理方法的最后一步，在把凭证放进
	 * 登录响应之前）。
	 *
	 * <p>
	 * <b>并发约定</b>：实现必须线程安全；正常调用发生在会话的串行上下文里
	 * （{@code CmdPbRequestListener} 的调用点），所以同一会话不会并发调用它。
	 * 我仍然要求实现线程安全，是因为「正常路径不会并发」不足以排除调用方写错。
	 *
	 * @param reliableSession 已完成登录的可靠通道会话（TCP / WebSocket 会话）；
	 *                        会话已经不存在时不做任何事并返回 {@code null}（正常竞态，实现里留日志）
	 * @return UDP 会话认领凭证（16 字节原始值，由业务决定怎么编码进登录响应）；
	 *         <b>本引擎没有 UDP 端点时为 {@code null}</b>（表示「登录响应里不加这个字段」）
	 */
	byte[] completeLogin(SessionIdentifier reliableSession);
}