package com.zyd.game.loginserver.env;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.redis.RedisNode;

/**
 * 为每个环境打开独立的会话 Redis 节点。
 *
 * <p>抽成端口是为了在组合根测试中替换为内存实现，生产实现见 {@link JedisSessionRedisFactory}。
 * 实现方负责建立连接并做一次只读探活；连接不可用时抛异常让启动失败。
 */
public interface SessionRedisFactory {

    /**
     * @param envId  环境 id（用于节点命名与日志）
     * @param config 该环境生效的 Redis 配置
     * @return 已探活成功的会话 Redis 节点（关闭由环境生命周期负责）
     */
    RedisNode open(int envId, LoginProperties.Redis config);
}
