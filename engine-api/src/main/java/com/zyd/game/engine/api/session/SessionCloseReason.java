package com.zyd.game.engine.api.session;

/**
 * 会话关闭原因常量类，定义了所有可能的会话关闭原因字符串。
 * <p>
 * 我把它做成字符串常量而不是枚举，是因为这些值要进日志与事件通知（跨进程可读）；
 * 用枚举的话日志里会变成 {@code KCP_DEAD_LINK} 这种「得回代码里查」的形式，
 * 而我要的是「拿着日志就能定位连接异常断开的根因」。
 * <p>
 * 因此它们是<b>线上可读的取值</b>：改名等于让历史日志与新的对不上，所以我只增不改。
 */
public class SessionCloseReason {
	
	/** 接收会话异常。我单列它：接不进来和接进来之后出问题，要分开查。 */
	public static final String ACCEPT_SESSION_EXCEPTION = "accept_session_exception";
	/** 注册会话异常（会话已建立但登记失败）。我单列它，否则会与"接收失败"混成一条。 */
	public static final String REGISTER_SESSION_EXCEPTION = "register_session_exception";
	/** 服务器关闭。我用它区分"我们主动关"与"对端断开" —— 压测里这两类数不能混算。 */
	public static final String SERVER_CLOSED = "server_closed";
	/** 远程主机主动关闭（正常下线）。我把它与异常断开分开：它不该进告警。 */
	public static final String REMOTE_CLOSED = "remote_closed";
	/** 读时异常。我不复用"非法请求"：字节坏了与客户端发错是两回事。 */
	public static final String READ_EXCEPTION = "read_exception";
	/** 写出队列满。我把它当背压信号：出现它说明下游慢，而不是客户端坏。 */
	public static final String OUT_QUEUE_OVERFLOW = "out_queue_overflow";
	/** 写时异常。我把它与"队列满"分开：前者是通道坏了，后者只是慢。 */
	public static final String WRITE_EXCEPTION = "write_exception";
	/** 非法管理员（admin 通道鉴权失败）。我单独取值，好直接按它统计爆破尝试。 */
	public static final String ILLEGAL_ADMIN = "illegal_admin";
	/** 验证超时。我把它与"空闲踢出"分开：它只发生在登录窗口内。 */
	public static final String VALIDATE_TIMEOUT = "validate_timeout";
	/** 空闲时间过长被踢。我按"业务期空闲"定义它；登录窗口内的超时走上面的验证超时。 */
	public static final String IDLE_KICK_OUT = "idle_kick_out";
	/** 非法请求。我只在"客户端发得不对"时用它（序号错乱、越权也归这里）。 */
	public static final String ILLEGAL_REQUEST = "illegal_request";
	/**
	 * 数据报没有落在帧边界上（<b>UDP 专属</b>，2026-10-14 加）。
	 * <p>
	 * 含义：某个数据报的载荷里出现了一段"半截帧"（长度前缀声明的字节数超过了数据报里剩下的字节）。
	 * 裸 UDP 上这不能像 TCP 那样"等下一个数据报补齐" —— 丢一个数据报就会让后续字节全部错位。
	 * <p>
	 * <b>2026-10-19（D8）起我不用它关会话了</b>：UDP 的累积器改成了「数据报本身」，
	 * 于是半截帧只剩「这个数据报自己不成帧」这一个含义，处置是<b>丢弃该数据报 + 计数</b>。
	 * 原因很硬：源地址可伪造，而会话由源地址决定 —— 「一条坏包 → 关会话」等于
	 * <b>任何人都能一条包踢掉任意在线玩家</b>（见 {@code UdpInboundHandler} 的类注释）。
	 * <p>
	 * <b>我保留这个常量、没有删</b>：① 它是 {@code SessionCloseReason} 这个<b>契约层</b>的取值，
	 * 删掉是源码不兼容；② 将来叠 KCP 之后「数据报不成帧」仍可能是一种值得单独区分的关闭原因
	 * （那时由可靠层决定要不要关，而不是由一条裸数据报决定）。
	 * <p>
	 * 我给它单独一个原因值而不是复用 {@link #ILLEGAL_REQUEST}：前者是「客户端发得不对」，
	 * 后者还包含序号错乱、越权等情形 —— 混在一起会让「是不是压测端把大消息拆包了」查不出来。
	 */
	public static final String UDP_PARTIAL_DATAGRAM = "udp_partial_datagram";

	/**
	 * 认领本 UDP 会话的那条<b>可靠通道</b>会话已经关闭，UDP 会话被连带关闭（<b>UDP 专属</b>，2026-10-16 加）。
	 * <p>
	 * 含义：可靠通道（TCP / WebSocket）是玩家的<b>身份来源</b> —— UDP 会话没有自己的登录，
	 * 它只是「拿一张凭证认领来的」。所以可靠通道一断，这条 UDP 会话就<b>不该再能发业务消息</b>
	 * （否则「玩家已离线、操作还能到达业务」）。两条触发路径共用这一个原因值：
	 * <ul>
	 *   <li><b>事件路径</b>（加速）：订阅 {@code SessionCloseEvent} 后立刻关，省下「等它下次发数据报」
	 *       这段时间的资源占用；</li>
	 *   <li><b>使用前校验</b>（不变量兜底）：会话事件走 {@code submitNonCritical}，
	 *       <b>关服时允许丢弃</b>，所以只靠事件会 fail-open —— 入站处理前必须再查一次
	 *       「绑定的可靠会话还在不在」。</li>
	 * </ul>
	 * 我没有区分这两条路径，是因为它们表达的是同一件事（归属没了）；差别只在「哪条路径先发现」，
	 * 而那个差别在日志里（两条日志的措辞不同）已经能看出来。
	 */
	public static final String RELIABLE_SESSION_CLOSED = "reliable_session_closed";

	/**
	 * KCP 连接已<b>死链</b>：某个分段的重传次数达到上限（{@code deadLink}），KCP 判定这条连接
	 * 无法推进（<b>KCP 专属</b>，2026-10-17 加）。
	 * <p>
	 * <b>我为什么给它单独一个原因值</b>：它与「空闲超时」和「读异常」的处置完全不同 ——
	 * 空闲是「对端不发消息」，读异常是「收到的字节坏了」，而<b>死链是「我们发的消息一直收不到确认」</b>：
	 * 网络单向不通 / 对端进程卡死 / NAT 映射过期。混进 {@code IDLE_KICK_OUT} 会让
	 * 「客户端还在发、服务端却发不回去」这种故障查不出来。
	 * <p>
	 * <b>它不会由裸 UDP 产生</b>：裸 UDP 没有重传，也就没有「死链」。而裸 UDP 的坏数据报
	 * <b>不</b>关会话（源地址可伪造，见 {@code UDP_PARTIAL_DATAGRAM} 的注释）—— 两者不矛盾：
	 * 坏包是单条数据报的问题，死链是整条连接已经无法推进。
	 */
	public static final String KCP_DEAD_LINK = "kcp_dead_link";

}