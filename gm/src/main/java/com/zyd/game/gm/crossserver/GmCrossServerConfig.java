package com.zyd.game.gm.crossserver;

import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zyd.game.redis.RedisManager;
import com.zyd.game.redis.RedisNodeSpec;

/**
 * 跨服匹配队列只读查询的装配：<b>只在 {@code gm.crossserver.enabled=true} 时创建</b>。
 *
 * <p><b>开启后缺 {@code gm.crossserver.redis.host} 或端口越界直接启动失败</b>（与战区工作台同一口径）：
 * 页面能开但每个请求都失败，比「功能没开」更难排查。
 *
 * <p>Redis 连接池走 {@link RedisManager} 统一管理（节点别名 {@value #REDIS_NODE}），进程退出时由它关闭。
 */
@Configuration
@EnableConfigurationProperties(GmCrossServerProperties.class)
@ConditionalOnProperty(name = "gm.crossserver.enabled", havingValue = "true")
public class GmCrossServerConfig {

    /** 匹配队列只读查询在 {@link RedisManager} 里的节点别名。 */
    public static final String REDIS_NODE = "gm_crossserver_queue";

    @Bean
    public CrossServerQueueReader crossServerQueueReader(GmCrossServerProperties properties) {
        GmCrossServerProperties.Redis redis = properties.redis();
        if (redis == null || redis.host() == null || redis.host().isBlank()) {
            throw new IllegalStateException("已开启 GM 跨服匹配队列查询（gm.crossserver.enabled=true），但没有配置 "
                    + "gm.crossserver.redis.host；页面能开、每个请求都会失败，不如一开始就拒绝启动。"
                    + "要么配好匹配队列 Redis 地址，要么显式设置 gm.crossserver.enabled=false");
        }
        if (redis.port() <= 0 || redis.port() > 65535) {
            throw new IllegalStateException("gm.crossserver.redis.port 越界（1..65535）：" + redis.port());
        }
        if (redis.db() < 0) {
            throw new IllegalStateException("gm.crossserver.redis.db 不能为负：" + redis.db());
        }
        RedisManager manager = RedisManager.instance();
        manager.init(List.of(new RedisNodeSpec(REDIS_NODE, redis.host().trim(), redis.port(), redis.db(),
                8, 4, 1_000L, true, 2_000, 2_000)));
        return new RedisCrossServerQueueReader(manager.getRedisNode(REDIS_NODE));
    }

    @Bean
    public GmCrossServerService gmCrossServerService(CrossServerQueueReader reader, GmCrossServerProperties properties) {
        return new GmCrossServerService(reader, properties.maxQueues(), properties.maxEntries(),
                System::currentTimeMillis);
    }
}
