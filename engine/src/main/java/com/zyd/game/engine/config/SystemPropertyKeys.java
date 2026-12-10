package com.zyd.game.engine.config;

/**
 * 系统属性键常量，定义通过 -D 参数传入的配置键名。
 * <p>
 * 启动时通过 System.getProperty() 获取对应的值。
 */
public class SystemPropertyKeys {

	/** log4j2配置位置 */
	public static final String LOG4J2_CONFIG = "log4j.configurationFile";
	/** GameServerEngine engine.yaml配置路径 */
	public static final String CONFIG_PATH = "com.zyd.game.engine.configPath";
	/** GameServerEngine workspace.yaml配置路径 */
	public static final String WORKSPACE_CONFIG_PATH = "com.zyd.game.engine.workspaceConfigPath";
	/** protobuf DescriptorSet文件存放路径 */
	public static final String PROTO_DESCRIPTOR_SET_PATH = "com.zyd.game.engine.protoDescSetPath";
	/** protobuf 映射文件存放路径 */
	public static final String PROTO_MAPPING_PATH = "com.zyd.game.engine.protoMappingPath";

	/**
	 * <b>强制传输实现</b>：{@code auto}（默认）/ {@code nio} / {@code epoll}。
	 * <p>
	 * <b>为什么需要它</b>：要回答"epoll 比 NIO 快多少"，必须<b>同一内核、同一网络栈</b>下只换实现 ——
	 * 否则量到的是"两台机器/两套虚拟化"的差别（2026-10-27 实测踩到：Windows/NIO 35 197 往返/秒
	 * vs WSL2/epoll 27 161，那组数字不能相减，见 {@code windowbench/results/2026-10-27_wsl-epoll-correctness/}）。
	 * <p>
	 * <b>取值语义</b>：
	 * <ul>
	 *   <li>{@code auto}（或没写）= 有 epoll 就用 epoll，否则 NIO（原行为，不变）；</li>
	 *   <li>{@code nio} = <b>即使有 epoll 也强制用 NIO</b>（对照组）；</li>
	 *   <li>{@code epoll} = <b>必须有 epoll</b>，取不到就<b>启动期失败</b>并给出原因 ——
	 *       静默降级会让"我在量 epoll"变成一句假前提，而那正是这条开关存在的理由。</li>
	 * </ul>
	 * 非法取值一律启动期失败（拼错不许静默当 auto）。
	 */
	public static final String TRANSPORT_IMPL = "com.zyd.game.engine.transport.impl";

	/**
	 * <b>【仅基准对比用】KCP 推进方式</b>：{@code scheduled}（默认）/ {@code full-scan}。
	 *
	 * <p>
	 * <b>为什么需要它</b>：要回答"按需调度到底省了多少"，必须有<b>同一份代码、同一台机器、
	 * 只差这一个开关</b>的对照组。否则拿历史数据比，量到的是"机器/时段差异"而不是"改动效果"
	 * （与 {@link #TRANSPORT_IMPL} 同一个理由）。2026-12-10 实测：1 万空闲连接下
	 * {@code full-scan} 约单核 20%、{@code scheduled} 约 0.2%。
	 *
	 * <p>
	 * <b>取值语义</b>：
	 * <ul>
	 *   <li>{@code scheduled}（或没写）= 现在的行为：{@link com.zyd.game.engine.transport.kcp.KcpTicker}
	 *       按会话按需挂任务，外加 1 秒安全网；</li>
	 *   <li>{@code full-scan} = <b>改造前的行为</b>：每 {@code kcp.interval}（默认 10ms）对<b>所有</b>
	 *       会话调一次 {@code tick}。空闲连接也会被扫 —— 这正是对照组。</li>
	 * </ul>
	 * 非法取值一律<b>启动期失败</b>（拼错不许静默当 {@code scheduled}）：否则你以为在跑对照组，
	 * 实际跑的还是默认路径，两轮数字一样却找不出原因。
	 *
	 * <p>
	 * <b>生产不要设置它</b>：{@code full-scan} 是性能退化的那一侧，留着只为可复现的 A/B。
	 */
	public static final String KCP_TIMER_MODE = "com.zyd.game.engine.kcp.timerMode";

}