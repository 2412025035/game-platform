package com.zyd.game.engine.session;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.api.session.MsgSeqGenerator;

import com.zyd.game.base.util.Strings;
import com.zyd.game.engine.util.ChannelIpHelper;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.constants.ConfigConst;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.util.concurrent.Future;
import io.netty.util.concurrent.GenericFutureListener;

import java.util.Iterator;
import java.util.Map;
import java.util.Map.Entry;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 会话实现基类，封装Netty Channel并提供消息读写、会话状态管理等功能。
 * <p>
 * 核心职责：
 * <ul>
 *   <li>消息发送：通过Channel写出ByteBuf，支持单播和广播</li>
 *   <li>输入缓冲：维护 {@link MyByteBuffer} 用于解决TCP粘包/断包</li>
 *   <li>会话状态：验证状态、关闭标记、消息序号等</li>
 *   <li>流量控制：写缓冲区水位检查，防止OOM</li>
 * </ul>
 *
 * @see Session
 * @see com.zyd.game.engine.transport.tcp.TCPSessionImpl
 * @see com.zyd.game.engine.transport.websocket.WebSocketSessionImpl
 */
public abstract class SessionImpl implements Session, SessionIdleView {

	private static final AtomicInteger sessionIdGen = new AtomicInteger(0);

	private final Integer sessionIdKey;
    private final AtomicBoolean closed;
    protected final Channel channel;
    private final String ip;
    private final AtomicBoolean validated;
    private final AtomicBoolean willClose;
    private final MyByteBuffer inByteBuffer;
	private long registerTimeNS;
	/**
	 * 最近一次收到请求的时间（{@code System.nanoTime()}）。
	 * <p>
	 * <b>必须 volatile</b>：写发生在 Netty IO 线程（{@code AbstractInboundHandler} 切出完整包时），
	 * 读发生在空闲检测线程（{@link SessionScheduler#THREAD_NAME} 周期扫描）。两者之间没有其它同步点，
	 * 非 volatile 时读线程可能长期看到陈旧值 —— 表现是"在线用户被判空闲踢下线"或"真空闲的会话永不踢"。
	 * <p>
	 * 不需要 CAS：{@code nanoTime()} 单调递增，并发写最多是"后写覆盖先写"，
	 * 而空闲判定只关心"最近一次"的量级，丢一次更新不影响结论。
	 */
	private volatile long latestRqstTimeNS;
	private long latestIdleTriggerTimeNS;
	private ConcurrentHashMap<Class<?>, Object> propMap;
	private MsgSeqGenerator rqstSeqGenerator;
	private MsgSeqGenerator rspnSeqGenerator;

    /**
     * 会话级上行累积器的推荐上限（字节）。
     * <p>
     * <b>为什么不能沿用固定值</b>（2026-12-04 实测）：过去这里用的是
     * {@link ConfigConst#TCP_SESSION_IN_BYTE_BUFFER_MAX_CAPACITY}（8KB），而
     * {@code engine.yaml} 的 {@code tcpInByteNumLimit} 默认是 64KB。于是 TCP / WebSocket 收到一条
     * 超过 8KB 的<b>合法</b>大包时，{@code AbstractInboundHandler.feedAndDispatch} 调用
     * {@code MyByteBuffer.put(byteBuf)} 就会抛 {@code IndexOutOfBoundsException}，
     * 被 {@code exceptionCaught} 当成读异常并<b>断开一条完全合法的连接</b>。
     * <p>
     * <b>为什么取 2 倍</b>：一次 socket 读可能带回<b>不止一帧</b>（粘包），且缓冲区里可能还残留
     * 半帧；只按「长度前缀 + 单帧上限」算，遇到「残留半帧 + 一次读回多帧」仍会溢出。
     * 2 倍是"够用且不无界"的折中：上限只是容量天花板，实际内存仍按需增长（初始 1KB）。
     * <p>
     * <b>它只对「自己累积」的会话有意义</b>：UDP / KCP 走 {@code dispatchFramesOnly}，
     * 累积器就是数据报本身，不需要会话级缓冲（见三参构造器传 0 的语义）。
     *
     * @param inByteNumLimit {@code engine.yaml} 的 {@code tcpInByteNumLimit}（单帧上限）
     * @return 正数；不小于 {@link ConfigConst#TCP_SESSION_IN_BYTE_BUFFER_MAX_CAPACITY}
     */
    public static int recommendedInBufferMaxCapacity(int inByteNumLimit) {
        long frameCeiling = (long) ConfigConst.MESSAGE_BYTE_NUM_SIZE + Math.max(0, inByteNumLimit);
        long recommended = 2L * frameCeiling;
        long floored = Math.max(ConfigConst.TCP_SESSION_IN_BYTE_BUFFER_MAX_CAPACITY, recommended);
        return (int) Math.min(floored, Integer.MAX_VALUE);
    }

    public SessionImpl(Channel channel) {
        this(channel, null, ConfigConst.TCP_SESSION_IN_BYTE_BUFFER_MAX_CAPACITY);
    }

    public SessionImpl(Channel channel, String ip) {
        this(channel, ip, ConfigConst.TCP_SESSION_IN_BYTE_BUFFER_MAX_CAPACITY);
    }

    /**
     * @param inBufferMaxCapacity 上行累积器上限（字节）；{@code <= 0} 表示<b>本会话不使用会话级累积器</b>
     *                            （UDP / KCP：它们用 {@code dispatchFramesOnly}，累积器就是数据报本身）。
     *                            TCP / WebSocket 传 {@link #recommendedInBufferMaxCapacity(int)}。
     */
    public SessionImpl(Channel channel, String ip, int inBufferMaxCapacity) {
        this.sessionIdKey = sessionIdGen.incrementAndGet();
        this.closed = new AtomicBoolean(false);
        this.channel = channel;
        this.ip = Strings.isEmpty(ip) ? ChannelIpHelper.getNettyChannelIP(channel) : ip;
        this.latestRqstTimeNS = this.registerTimeNS = System.nanoTime();
        this.latestIdleTriggerTimeNS = -1;
        this.propMap = new ConcurrentHashMap<>();
        this.validated = new AtomicBoolean(false);
        this.willClose = new AtomicBoolean(false);
        this.setPropValue(Session.class, this);
        this.rqstSeqGenerator = DefaultMsgSeqGenerator.instance;
        this.rspnSeqGenerator = DefaultMsgSeqGenerator.instance;
        this.inByteBuffer = inBufferMaxCapacity <= 0
                ? null
                : new MyByteBuffer(channel.alloc(), ConfigConst.TCP_SESSION_IN_BYTE_BUFFER_INITIAL_CAPACITY,
                        inBufferMaxCapacity);
    }

    protected final boolean canWrite() {
        return channel.isWritable() && !willClose.get();
    }

    public boolean writeOutByteBuf(ByteBuf byteBuf, Consumer<Boolean> listener) {
        if (canWrite()) {
            if (listener == null) {
                channel.writeAndFlush(byteBuf);
            } else {
                channel.writeAndFlush(byteBuf).addListener(f -> listener.accept(f.isSuccess()));
            }
            return true;
        }
        if (listener != null) listener.accept(Boolean.FALSE);
        return false;
    }

    public boolean close(String reason) {
        if (closed.get()) {
            return false;
        }
        EngineLogger.defaultLog.debug("<SessionImpl> closing session(IP={}, sessionId={}), reason={}", ip, sessionIdKey, reason);
        willClose.set(true);// 以防万一~~
        closeTransport().addListener((GenericFutureListener<Future<Void>>) future -> {
            closed.compareAndSet(false, true);
            EngineLogger.defaultLog.debug("<SessionImpl> session closed(IP={}, sessionId={}), reason={} isSuc={}", ip, sessionIdKey, reason, future.isSuccess());
            // UDP / KCP 没有会话级累积器（null），释放前必须判空：
            // 不加这个判断，每次关闭一条 UDP/KCP 会话都会抛 NPE，而关闭路径的异常会被
            // SessionManager 吞成一条 error 日志 —— 表现为"关不掉的会话越来越多"且查不出原因。
            MyByteBuffer inBuffer = this.inByteBuffer;
            if (inBuffer != null) {
                inBuffer.release();
            }
        });
        return true;
    }

    /**
     * 关闭底层传输，返回"关闭完成"的 future。
     * <p>
     * <b>为什么这是一处可覆盖的钩子</b>（2026-10-14 晚加 UDP 时抽出）：TCP / WebSocket 的会话
     * 各自拥有一条 Channel，关会话就是关那条 Channel；而 <b>UDP 的会话与 Channel 不是一对一</b> ——
     * 一条 DatagramChannel 服务<b>全部</b>对端，关掉一个会话绝不能关掉那条共享 Channel
     * （那会把同一个端点上的所有玩家一起断掉，而且现象是"随机掉线"）。
     * UDP 的实现返回一个<b>已完成</b>的 future，于是"标记关闭 + 释放输入缓冲"照常发生，
     * 只是不碰 Channel。
     * <p>
     * 默认实现 = 关自己的 Channel，与改造前逐字节一致。
     */
    protected Future<Void> closeTransport() {
        return channel.close();
    }

    /**
     * 会话级上行累积器；<b>{@code null} = 本会话不使用它</b>（UDP / KCP）。
     * <p>
     * 只有「字节流可以断在任何位置」的传输（TCP / WebSocket）才需要它：半个帧要留在缓冲里等后续。
     * UDP / KCP 的累积器就是数据报 / 一条完整消息本身（见 {@code AbstractInboundHandler#dispatchFramesOnly}），
     * 因此构造时传 0、这里是 {@code null}。对它调 {@code put} 会 NPE —— 那是误用，
     * 说明调用方走了 {@code feedAndDispatch} 而不是 {@code dispatchFramesOnly}。
     */
	public MyByteBuffer getInByteBuffer() {
        return this.inByteBuffer;
	}

	public long getLatestRqstTimeNS() {
		return latestRqstTimeNS;
	}

	public void updateLatestRqstTimeNS() {
		this.latestRqstTimeNS = System.nanoTime();
	}

	public void setLatestIdleTriggerTimeNS(long latestIdleTriggerTimeNS) {
		this.latestIdleTriggerTimeNS = latestIdleTriggerTimeNS;
	}

	public long getLatestIdleTriggerTimeNS() {
		return latestIdleTriggerTimeNS;
	}

	public boolean setWillClose() {
		return willClose.compareAndSet(false, true);
	}

	// ========== 实现接口 ==========

	@Override
	public Integer getSessionIdKey() {
		return sessionIdKey;
	}

	@Override
	public String getIP() {
		return ip;
	}

	@Override
	public long getRegisterTimeNS() {
		return registerTimeNS;
	}

	@Override
	public boolean identifierEquals(SessionIdentifier identifier) {
		// 编号可能被回收重用,加上注册时间的判断保证正确
		return sessionIdKey.equals(identifier.getSessionIdKey()) && getRegisterTimeNS() == identifier.getRegisterTimeNS();
	}

	@SuppressWarnings("unchecked")
	@Override
	public <T> T getPropValue(Class<?> clazz) {
		return (T) propMap.get(clazz);
	}

	@Override
	public <T> void setPropValue(Class<?> clazz, T propValue) {
		propMap.put(clazz, propValue);
	}

	@Override
	public void removePropValue(Class<?> clazz) {
		propMap.remove(clazz);
	}

	@Override
	public boolean isClosed() {
		return closed.get();
	}

	@Override
	public boolean isValidated() {
		return validated.get();
	}

	@Override
	public boolean setValidated() {
		return this.validated.compareAndSet(false, true);
	}

	@Override
	public boolean isWillClose() {
		return willClose.get();
	}
	
	@Override
	public int nextRqstSeq() {
		return rqstSeqGenerator.nextMsgSeq(this);
	}

	@Override
	public void setRqstSeqGenerator(MsgSeqGenerator msgSeqGenerator) {
		this.rqstSeqGenerator = msgSeqGenerator;
	}

	@Override
	public int nextRspnSeq() {
		return rspnSeqGenerator.nextMsgSeq(this);
	}

	@Override
	public void setRspnSeqGenerator(MsgSeqGenerator msgSeqGenerator) {
		this.rspnSeqGenerator = msgSeqGenerator;
	}

	@Override
	public int hashCode() {
		return sessionIdKey;
	}

	@Override
	public boolean equals(Object obj) {
		if (this == obj)
			return true;
		if (obj == null)
			return false;
		if (getClass() != obj.getClass())
			return false;
		SessionImpl other = (SessionImpl) obj;
		if (sessionIdKey == null) {
            return other.sessionIdKey == null;
		} else return sessionIdKey.equals(other.sessionIdKey);
    }

	@Override
	public String toString() {
		StringBuilder builder = new StringBuilder();
		builder.append("SessionImpl[sessionId=");
		builder.append(sessionIdKey);
		builder.append(", isValidated=");
		builder.append(validated);
		builder.append(", closed=");
		builder.append(closed);
		builder.append(", ip=");
		builder.append(ip);
		builder.append(", prop=");
		toString(builder, propMap);
		builder.append("]");
		return builder.toString();
	}

	public void toString(StringBuilder sb, Map<Class<?>, Object> map) {
		Iterator<Entry<Class<?>, Object>> i = map.entrySet().iterator();
		if (!i.hasNext()) {
			sb.append("{}");
			return;
		}
		sb.append('{');
		for (;;) {
			Entry<Class<?>, Object> e = i.next();
			Class<?> key = e.getKey();
			Object value = e.getValue();
			if (key == Session.class) {
				if (!i.hasNext()) {
					sb.append('}');
					return;
				}
				continue;
			}
			sb.append(key.getSimpleName());
			sb.append('=');
			sb.append(value == map ? "(this Map)" : value);
			if (!i.hasNext()) {
				sb.append('}');
				return;
			}
			sb.append(',').append(' ');
		}
	}

}