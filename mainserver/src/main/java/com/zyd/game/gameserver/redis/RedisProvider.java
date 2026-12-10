package com.zyd.game.gameserver.redis;

import com.zyd.game.gameserver.MyResourceRoot;
import com.zyd.game.gameserver.config.ConfigInitial;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.gameserver.zone.config.ZoneResourceConfig;
import com.zyd.game.redis.RedisManager;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.redis.RedisNodeSpec;

import java.util.List;
import java.util.Objects;

/**
 * Redis 节点入口：启动链里按资源库配置建池，并把「按用途取节点」暴露给区服侧。
 *
 * <p><b>2026-11-18 换掉外部客户端模块</b>：节点表、连接池、命令实现全部改成自有
 * （{@link RedisManager} + {@code JedisRedisNode} + {@link RedisConfigLoader}），
 * 配置来源与查找语义不变（仍是 {@code RedisSource} 表 + {@code redisresourceconf}，
 * 2026-11-19 起由自有 {@code ScopedConf} 读）。
 *
 * <p><b>能力上的变化（必须知道）</b>：命令级监控（{@code EnableMonitor} /
 * {@code EnableLogCommandDetail}）随外部模块一起退出 —— 自有监控出口没有 Jedis 命令钩子。
 * 这在自有引擎下本来就不生效（外部监控栈从未装配，且已于 2026-11-19 退出），所以是「删掉一条从未跑过的路径」，
 * 不是能力回退；要用时在 {@link RedisNode} 上另做，不要在调用点自己包。
 */
public final class RedisProvider implements ConfigInitial {

	public static final RedisProvider instance = new RedisProvider();

	private RedisProvider() {
	}

	@Override
	public void initial() {
		List<RedisNodeSpec> specs = RedisConfigLoader.load(MyResourceRoot.jdbc(), MyResourceRoot.appScopes());
		RedisManager.instance().init(specs);
		MainLogger.defaultLog.info("<RedisProvider> Redis 命令级指标未启用：自有监控出口不提供 Jedis 命令钩子"
				+ "（节点注册与读写不受影响；外部模块已于 2026-11-18 退出）");
	}

	@Override
	public void destory() {
		RedisManager.instance().shutdown();
	}

	/**
	 * <b>不常用</b>
	 * 
	 * @param redisNodeName
	 *            节点名,比如“cache_88_62001”
	 * @return
	 */
	public RedisNode getRedisNode(String redisNodeName) {
		return RedisManager.instance().getRedisNode(redisNodeName);
	}

	/**
	 * @param zone
	 * @param redisNodeType
	 *            节点类型名，比如“cache”，详见类<code>RedisNames</code>
	 * @return
	 */
	public RedisNode getRedisNode4Zone(Zone zone, String redisNodeType) {
		return zone.getRedisNode(redisNodeType);
	}
	
	/**
	 * @param zoneResource
	 * @param redisNodeType
	 *            节点类型名，比如“cache”，详见类<code>RedisNames</code>
	 * @return
	 */
	public RedisNode getRedisNode4ZoneResource(ZoneResourceConfig zoneResource, String redisNodeType) {
		return zoneResource.getRedisNode(redisNodeType);
	}

	/**
	 * @param zoneId
	 * @param redisNodeType
	 *            节点类型名，比如“cache”，详见类<code>RedisNames</code>
	 * @return
	 */
	public RedisNode getRedisNode4Zone(Integer zoneId, String redisNodeType) {
		Zone zone = ZoneService.instance.getZone(zoneId);
		Objects.requireNonNull(zone, String.format("<RedisProvider> zone not exist! zoneId=%d", zoneId));
		return zone.getRedisNode(redisNodeType);
	}
}
