package com.zyd.game.engine.api.session;

/**
 * 服务器会话接口，代表一个客户端与服务器的连接。
 * <p>
 * 我让它继承 {@link SessionIdentifier}（会话标识能力），再把三类能力挂上来：
 * <ul>
 *   <li>属性存储：基于 Class 作为 key 的类型安全属性映射</li>
 *   <li>生命周期状态：是否已关闭、是否已验证、是否即将关闭</li>
 *   <li>消息序号：上下行消息的序号生成器（默认恒 0，未启用校验）</li>
 * </ul>
 * <p>
 * 我为什么把「属性存储」放在会话上、而不是让业务自己维护一张 Map：会话的生死由运行时管，
 * 业务拿不到「会话被关掉」这个时刻（关闭回调里会话对象可能已经不可用），
 * 所以属性必须挂在会话上、跟着它一起释放 —— 否则就是一张永远不清理的泄漏表。
 * <p>
 * 实现类（{@code SessionImpl} 等）在 engine 运行时模块；本接口在 engine-api，
 * 于是业务代码能拿到会话却不需要依赖 Netty 与运行时实现。
 *
 * @see SessionIdentifier
 * @see MsgSeqGenerator
 */
public interface Session extends SessionIdentifier {

	public <T> T getPropValue(Class<?> clazz);

	public <T> void setPropValue(Class<?> clazz, T propValue);

	public void removePropValue(Class<?> clazz);

	/**
	 * 判断会话是否关闭。关闭的会话将不再处理上下行消息。
	 * <p>
	 * 我用一个布尔标志而不是「抛异常」来表达关闭：关闭是高频正常事件（玩家掉线），
	 * 让每条上行消息都靠异常分支处理，会把正常路径变成异常路径。
	 *
	 * @return {@code true} 表示已关闭
	 */
	public boolean isClosed();

	/**
	 * 判断会话是否验证过。
	 * <p>
	 * 「已验证」只有一条置位路径：{@code ServerContext#completeLogin}（或 admin 通道）。
	 * 我把它做成单向开关 —— 没有「取消验证」，因为一条会话一旦确认过身份，
	 * 把它退回未验证只会让「该不该处理业务消息」变成两套逻辑。
	 *
	 * @return {@code true} 表示已验证
	 */
	public boolean isValidated();

	public boolean setValidated();

	/**
	 * 判断会话是否即将关闭。即将关闭的会话将不再处理上行消息，但下行还能发完。
	 * <p>
	 * 我要这个中间态，是因为直接 {@code close()} 会把「已经排队的下行」一起丢掉：
	 * 业务踢人时通常要先发一条「你被踢了」再关，否则客户端只看到连接断了、不知道为什么。
	 *
	 * @return {@code true} 表示即将关闭
	 */
	public boolean isWillClose();
	
	// 上下行消息加序号，用于识别"拷贝包"类外挂。
	// 注意：该机制默认未接线（DefaultMsgSeqGenerator 恒返回 0、setRqstSeqGenerator 零调用），
	// 因此默认不提供任何防护 —— 详见 MsgSeqGenerator 的说明。
	// 我保留这套接口而没有删掉：接线只需要「在会话创建处 set 一个生成器 + 在解码处校验」，
	// 删掉再写回来反而要重走一遍设计；但我不希望有人看到方法名就以为防护已经生效。

	/** 产出「服务端期望的下一个请求序号」。我默认实现恒为 0，等于不校验（见上面的说明）。 */
	public int nextRqstSeq();
	
	public void setRqstSeqGenerator(MsgSeqGenerator msgSeqGenerator);

	/** 产出下一个响应序号。我保留它但目前<b>无任何调用方</b>：下行序号在 AbstractCmdPbResponse 里写死 0。 */
	public int nextRspnSeq();

	public void setRspnSeqGenerator(MsgSeqGenerator msgSeqGenerator);
}