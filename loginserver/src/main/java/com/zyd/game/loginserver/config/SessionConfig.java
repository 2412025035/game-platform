package com.zyd.game.loginserver.config;

import java.time.Clock;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.location.SessionLocationWriter;
import com.zyd.game.loginserver.session.RedisSessionStore;
import com.zyd.game.loginserver.session.SessionStore;
import com.zyd.game.loginserver.session.SessionTokens;
import com.zyd.game.misc.key.RedisNames;
import com.zyd.game.redis.RedisManager;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.redis.RedisNodeSpec;

/**
 * 会话基础设施的装配：Redis 节点、会话存储、位置写入器。
 *
 * <p><b>为什么自己建 Redis 节点</b>：{@code RedisManager} 是「按名取节点」的进程级表，
 * 建池参数由组合根给（{@code data-support} 不认识配置来源）。网关只需要一个节点：
 * {@code session}（与游戏服共享，键名由 {@code SessionKeys} 固定）。
 *
 * <p><b>为什么节点名必须是 {@code session}</b>：游戏服按这个名字取节点读会话；
 * 换个名字就是连到另一个库，而两边都不报错。
 *
 * <p><b>关闭顺序</b>：Spring 销毁时先关 {@code RedisManager}（它管池），本类不再单独持有连接。
 */
@Configuration
@EnableConfigurationProperties(LoginProperties.class)
public class SessionConfig {

    /**
     * 会话 Redis 节点。
     *
     * @throws IllegalStateException 缺 host 或 port（启动失败，不静默）
     */
    @Bean
    public RedisNode sessionRedisNode(LoginProperties properties) {
        LoginProperties.Redis redis = properties.redis();
        if (redis == null) {
            throw new IllegalStateException("缺少配置 login.redis（会话 Redis 节点）；"
                    + "网关签不出会话就不能运行，见 docs/plans/todo/login-gateway-plan.md §5");
        }
        if (!RedisNames.SESSION.equals(redis.name())) {
            throw new IllegalStateException("login.redis.name 必须是 " + RedisNames.SESSION
                    + "（与游戏服同一节点），实际是 " + redis.name());
        }
        if (redis.host() == null || redis.host().isBlank() || redis.port() <= 0) {
            throw new IllegalStateException("login.redis.host / port 未配置：host=" + redis.host()
                    + " port=" + redis.port());
        }
        RedisManager.instance().init(java.util.List.of(new RedisNodeSpec(
                redis.name(), redis.host(), redis.port(), redis.maxTotal(), redis.maxIdle(),
                redis.maxWaitMillis(), true, redis.connectionTimeoutMs(), redis.soTimeoutMs())));
        RedisNode node = RedisManager.instance().getRedisNode(redis.name());
        try {
            // 只发一条只读 PING 等价 GET；连不上就在启动期失败，不把故障留到首次登录。
            node.get("__login_startup_check__");
        } catch (RuntimeException e) {
            node.close();
            throw new IllegalStateException("会话 Redis 连接不可用：" + redis.host() + ":" + redis.port(), e);
        }
        return node;
    }

    @Bean
    public SessionTokens sessionTokens() {
        return new SessionTokens();
    }

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    public SessionStore sessionStore(RedisNode sessionRedisNode, SessionTokens sessionTokens,
                                     Clock clock, LoginProperties properties) {
        LoginProperties.Session session = properties.session();
        if (session == null || session.ttlSeconds() <= 0) {
            throw new IllegalStateException("缺少配置 login.session.ttl-seconds（会话有效期，秒）");
        }
        return new RedisSessionStore(sessionRedisNode, sessionTokens, clock, session.ttlSeconds());
    }

    @Bean
    public SessionLocationWriter sessionLocationWriter(RedisNode sessionRedisNode) {
        return new SessionLocationWriter(sessionRedisNode);
    }
}
