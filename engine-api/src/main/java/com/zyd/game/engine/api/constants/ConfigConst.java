package com.zyd.game.engine.api.constants;

/**
 * 引擎配置常量，定义 Netty 线程数、消息包格式、缓冲区大小等不可变参数。
 * <p>
 * 我把这些值硬编码在编译期、而不放进配置文件，是因为它们属于「改了就换一套线格式/线程模型」的
 * 结构参数，不是运维该调的旋钮：放进 YAML 会让「线上跑的是哪套参数」变成部署问题，
 * 而这类参数一旦两边不一致，现象是协议错位而不是配置报错。
 * 真正需要按部署调的（端口、TLS、KCP 参数）都在 {@code transport.yaml} / {@code engine.yaml} 里。
 */
public class ConfigConst {
    /** 我给 boss 组留 1 个线程：它只接连接、不处理业务，多开只会多一次线程切换。 */
    public static final int NIO_EVENT_LOOP_BOSS_THREAD_NUM = 1;
    /** 4 个 worker 是我按"单机 IO 型服务"定的起点：真正的并发上限由 actor 窗口决定，不是这里。 */
    public static final int NIO_EVENT_LOOP_THREAD_NUM = 4;
	/** 每个会话一次最多读取次数。我加这个上限是为了让单个连接不能长期占住 EventLoop。 */
	public static final int MAX_READ_TIMES_PER_SESSION_ONCE = 10;
	/** 每个会话一次最多写出次数。我同样加上限：否则单个会话能把一次事件循环的预算吃光。 */
	public static final int MAX_WRITE_TIMES_PER_SESSION_ONCE = 10;
	
	/** 我把包长定成 4 字节：它同时是"单帧上限 2GB"和所有分帧代码的读法依据，改它等于换线格式。 */
	public static final int MESSAGE_BYTE_NUM_SIZE = 4;
	/** 消息类型我留 1 字节（最多 256 种）：与协议里 requestType 的宽度对齐，超了就得换线格式。 */
	public static final int MESSAGE_TYPE_SIZE = 1;
	/** TCP 请求的临时缓冲区我取 8K：一次读取够装下常见请求，又不至于为每条连接常驻一大块。 */
	public static final int TCP_REQUEST_TMP_BUFFER_SIZE = 8 * 1024;// 8K
	
	/** TCP 会话上行缓冲我从小起（1K）：绝大多数连接只发小包，让它按需长。 */
	public static final int TCP_SESSION_IN_BYTE_BUFFER_INITIAL_CAPACITY = 1024;// 1K
    /** 上行缓冲的上限我定 8K：超过说明对端在发超长帧，宁可让分帧逻辑报错也不要无界增长。 */
    public static final int TCP_SESSION_IN_BYTE_BUFFER_MAX_CAPACITY = 8 * 1024;//8K

	/** 新连接的缓冲区初始大小。我按"小起步、按需长"定：新连接绝大多数只发小包。 */
	public static final int NEW_CONN_BUFFER_INITIAL_CAPACITY = 1024;// 1K
	/** 新连接的缓冲区紧缩阈值：我取 256K，是为了让"曾经很大、现在很小"的连接把内存还回去。 */
	public static final int NEW_CONN_BUFFER_SHRINK_SIZE = 1 << 18;// 262144约26W

	/** 会话关闭任务的缓冲区初始大小。我也让小起步：它只带一小段收尾数据。 */
	public static final int SESSION_CLOSE_TASK_BUFFER_INITIAL_CAPACITY = 1024;// 1K
	/** 会话关闭任务的缓冲区紧缩阈值：我取 64K —— 关闭任务只带一小段收尾数据，阈值比常规连接更低。 */
	public static final int SESSION_CLOSE_TASK_BUFFER_SHRINK_SIZE = 1 << 16;// 65536

	/** 会话定时调度线程的关闭超时时间：我留 5 秒，够排空收尾任务，又不至于让关服卡住。 */
    public static final long SESSION_SCHEDULER_SHUTDOWN_AWATI_TIMEOUT_MS = 5000L;

	/** 管理员响应消息的 ByteBuffer 我按 128 起：admin 响应通常很短，大了纯属浪费。 */
	public static final int ADMIN_RESPONSE_BYTE_BUFFER_INIT_LENGTH = 128;
	/** 我把 cmd 字符串前缀定成 1 字节（即最长 255）：它出现在每帧头部，多 1 字节就是每帧多 1 字节。 */
	public static final int CMD_PB_MESSAGE_CMD_STRING_PREFIX_LENGTH = 1;
    /** 我把消息序列字段定成 4 字节：序号要能长期不回绕，2 字节在高频通道上几天就绕一圈。 */
    public static final int CMD_PB_MESSAGE_SEQ_FIELD_LENGTH = 4;
	/** 扩展 json 消息的 cmd 前缀长度。我让它与 protobuf 版一致（1 字节 = 最长 255），两种格式才可互查。 */
	public static final int CMD_JSON_MESSAGE_CMD_STRING_PREFIX_LENGTH = 1;
	/** 扩展 json 消息的序列字段长度。我同样取 4 字节，理由见 protobuf 版那条。 */
	public static final int CMD_JSON_MESSAGE_SEQ_FIELD_LENGTH = 4;

	/** 会话状态检测调度的初始延迟。我留着它只为兼容旧调用点，新代码不该再用（见下面那条的说明）。 */
	@Deprecated
	public static final long SESSION_STATE_CHECK_SCHEDULER_INIT_DELAY_MS = 1000;
	/** 会话状态检测调度的周期时间。我标了 @Deprecated：轮询式状态检测已被事件驱动取代，留着只为兼容旧调用点。 */
	@Deprecated
	public static final long SESSION_STATE_CHECK_SCHEDULER_PERIOD_MS = 1000;
    /** 会话处理任务的初始延迟：我留 1 秒，让引擎启动阶段先把端口/配置就绪，再开始跑周期任务。 */
    public static final long SESSION_PROCESS_TASK_SCHEDULER_INIT_DELAY_MS = 1000;
    /** 会话处理任务的周期时间：我取 500ms —— 它只做轻量巡检，不是业务节拍。 */
    public static final long SESSION_PROCESS_TASK_SCHEDULER_PERIOD_MS = 500;

}