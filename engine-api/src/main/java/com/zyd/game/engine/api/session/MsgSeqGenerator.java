package com.zyd.game.engine.api.session;

/**
 * 请求序号生成器抽象。我把它留在契约层，但目前<b>尚未接线</b> —— 别看到它以为防护已生效。
 * <p>
 * <b>当前状态：这是一个尚未接线的扩展点，默认不提供任何防护。</b>
 * 默认实现 {@code DefaultMsgSeqGenerator}（在 engine 运行时模块）恒返回 {@code 0}，而
 * {@code Session#setRqstSeqGenerator} 在本模块内<b>零调用</b> —— 也就是说
 * {@code CmdPbWithSeqMessageHandler}（在 engine 运行时模块）里的序号校验
 * 实际退化成"客户端报的 seq 必须等于 0，否则关会话"：
 * <b>既发现不了乱序、也发现不了重放</b>（常数序列重放任意次都能通过）。
 * <p>
 * 要让它真正生效需要两步（参考上游工程的实现思路）：
 * <ol>
 *   <li>登录成功后生成随机种子，调用
 *       {@code session.setRqstSeqGenerator(new XxxMsgSeqGenerator(seed))}；</li>
 *   <li>把种子随登录响应下发，客户端用同一算法产出同一串序号。</li>
 * </ol>
 * 实现约定：必须<b>无锁</b> —— 它会在会话的串行上下文里被调用
 * （当前是 {@code SessionRequestLane} 的 actor 邮箱，同 sessionIdKey 严格 FIFO），
 * 依赖"同会话串行"这一前提；一旦调用路径被改到并发上下文，序号生成会丢更新。
 *
 * @see Session
 */
public abstract class MsgSeqGenerator {

	abstract public int nextMsgSeq(Session session);

}