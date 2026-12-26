package com.zyd.game.loginserver.env;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.misc.key.RedisNames;
import com.zyd.game.redis.RedisManager;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.redis.RedisNodeSpec;

import java.util.List;

/**
 * 基于Jedis连接池的会话 Redis 节点工厂。
 *
 * <p>同一进程内多环境各自登记一个节点（别名 {@code session_env<id>}），
 * 节点配置中的 {@code database} 决定逻辑库编号；会话键名保持不变。
 */
public final class JedisSessionRedisFactory implements SessionRedisFactory {

    @Override
    public RedisNode open(int envId, LoginProperties.Redis redis) {
        if (redis == null) {
            throw new IllegalStateException("缺少配置 login.redis（环境 " + envId
                    + " 的会话 Redis 节点）；网关签不出会话就不能运行");
        }
        if (!RedisNames.SESSION.equals(redis.name())) {
            throw new IllegalStateException("环境 " + envId + " 的 login.redis.name 必须是 "
                    + RedisNames.SESSION + "（与游戏服同一节点），实际是 " + redis.name());
        }
        if (redis.host() == null || redis.host().isBlank() || redis.port() <= 0) {
            throw new IllegalStateException("环境 " + envId + " 的 login.redis.host / port 未配置：host="
                    + redis.host() + " port=" + redis.port());
        }
        String nodeName = RedisNames.SESSION + "_env" + envId;
        RedisManager.instance().init(List.of(new RedisNodeSpec(
                nodeName, redis.host(), redis.port(), redis.database(), redis.maxTotal(), redis.maxIdle(),
                redis.maxWaitMillis(), true, redis.connectionTimeoutMs(), redis.soTimeoutMs())));
        RedisNode node = RedisManager.instance().getRedisNode(nodeName);
        try {
            // 只发一条只读 GET 等价探活；连不上就在启动期失败，不把故障留到首次登录。
            node.get("__login_startup_check__");
        } catch (RuntimeException e) {
            node.close();
            throw new IllegalStateException("环境 " + envId + " 的会话 Redis 连接不可用："
                    + redis.host() + ":" + redis.port() + " database=" + redis.database(), e);
        }
        return node;
    }
}
