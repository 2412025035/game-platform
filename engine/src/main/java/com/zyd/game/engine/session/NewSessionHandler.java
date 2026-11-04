package com.zyd.game.engine.session;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.GameServerEngine;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 新会话处理器，负责连接数限制和IP黑白名单检查。
 * <p>
 * 检查策略：
 * <ol>
 *   <li>检查服务器总连接数是否超过限制</li>
 *   <li>IP白名单内的连接直接放行（不检查单IP连接数限制）</li>
 *   <li>IP黑名单内的连接直接拒绝</li>
 *   <li>其他IP检查单IP连接数是否超过限制</li>
 * </ol>
 */
class NewSessionHandler {
	private final GameServerEngine server;
	private final ConcurrentHashMap<String, AtomicInteger> ipCounterMap = new ConcurrentHashMap<String, AtomicInteger>();
	private final AtomicInteger totalSessionCounter = new AtomicInteger(0);

	NewSessionHandler(GameServerEngine server) {
		this.server = server;
	}

	public boolean checkSession(SessionImpl session) {
		String ip = session.getIP();
		// 检查总连接数
		if (!checkTotalChannelCount(ip)) {
			return false;
		}
		// 检查同一IP的连接数，防止恶意连接
		if (server.getConfig().isInIPWhiteList(ip)) {
			// 白名单里的可以不用检查IP连接数
			AtomicInteger counter = getIPCounterNotNull(ip);
			counter.incrementAndGet();
			totalSessionCounter.incrementAndGet();
			return true;
		} else if (server.getConfig().isInIPBlockList(ip)) {
			// 黑名单里的直接失败
			EngineLogger.defaultLog.warn("<SessionNewHandler> connection{} is block.", ip);
			return false;
		} else {
			AtomicInteger counter = getIPCounterNotNull(ip);
			if (counter.get() >= server.getConfig().getTCPMaxConnLimitPerIP()) {
				EngineLogger.defaultLog.warn("<SessionNewHandler> Too many connection from {}, maxConnLimitPerIP={}.", ip, server.getConfig()
						.getTCPMaxConnLimitPerIP());
				return false;
			}
			counter.incrementAndGet();
			totalSessionCounter.incrementAndGet();
			return true;
		}
	}

	private boolean checkTotalChannelCount(String ip) {
		// 检查当前服务器的连接数（设置一个预警值，较大），如果达到直接断开连接
		if (totalSessionCounter.get() >= server.getConfig().getTCPTotalMaxConnLimit()) {
			EngineLogger.defaultLog.warn("<SessionNewHandler> There are already too many connection, IP={} totalMaxConnLimit={}.", ip, server.getConfig()
					.getTCPTotalMaxConnLimit());
			return false;
		}
		return true;
	}

	public void descreaseIPAndChannelCounter(String ip) {
		totalSessionCounter.decrementAndGet();
		AtomicInteger counter = ipCounterMap.get(ip);
		if (counter != null) {
			int count = counter.decrementAndGet();
			// 下面处理不能保证线程安全，可能在移除时候，有新的连接加入，
			// 但出现几率较少，如果出现，造成的影响相当于IP连接数的限制被放宽一点，影响不大，
			// 如果要保证绝对安全，需要更大的锁，代码也更复杂，还是简单实现为好~
			if (count <= 0) {
				ipCounterMap.remove(ip);
			}
		}
	}

	private AtomicInteger getIPCounterNotNull(String ip) {
		AtomicInteger counter = ipCounterMap.get(ip);
		if (counter == null) {
			counter = new AtomicInteger(0);
			AtomicInteger _counter = ipCounterMap.putIfAbsent(ip, counter);
			if (_counter != null) {
				counter = _counter;
			}
		}
		return counter;
	}
}