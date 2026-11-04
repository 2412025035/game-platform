package com.zyd.game.engine.api.session;

/**
 * 会话标识接口：我把"会话的唯一身份"抽成一个轻量接口，而不是直接传 {@link Session}。
 * <p>
 * 我让它在消息发送、会话查找这类场景里替代完整的 Session 对象 ——
 * 避免传递完整的 Session 对象。
 *
 * @see Session
 */
public interface SessionIdentifier {

	/** 会话的唯一整数 ID。我用它做分片路由与哈希查找，所以它必须稳定、不能随重连变化。 */
	public Integer getSessionIdKey();

	/** 会话注册时间（纳秒）。我用它算"这条会话活了多久"，所以取 nanoTime 而不是墙钟。 */
	public long getRegisterTimeNS();
	
	/** 客户端 IP。我只在日志与鉴权里用它，不拿它做路由键（NAT 后同一 IP 会有多条会话）。 */
	public String getIP();
	
	/**
	 * 判断两个标识是否指向同一会话。我不复用 {@code equals}：这个比较要显式，避免与集合语义混淆。
	 *
	 * @param identifier 另一个会话标识
	 * @return true表示同一会话
	 */
	public boolean identifierEquals(SessionIdentifier identifier);

}