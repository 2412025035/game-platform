package com.zyd.game.loginserver.config;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.env.JedisSessionRedisFactory;
import com.zyd.game.loginserver.env.LoginEnvironment;
import com.zyd.game.loginserver.env.LoginEnvironmentFactory;
import com.zyd.game.loginserver.env.LoginEnvironmentRegistry;
import com.zyd.game.loginserver.env.SessionRedisFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

/**
 * 多环境装配：读取 {@code login.*} 共享配置与 {@code login.environments[]}，
 * 为每个环境构建独立运行时并注册到 {@link LoginEnvironmentRegistry}。
 *
 * <p>启动期严格校验：任一环境配置/连接/首次加载失败都会抛异常阻止进程启动。
 */
@Configuration
@EnableConfigurationProperties(LoginProperties.class)
public class LoginEnvironmentConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    @ConditionalOnMissingBean(SessionRedisFactory.class)
    public SessionRedisFactory sessionRedisFactory() {
        return new JedisSessionRedisFactory();
    }

    @Bean(destroyMethod = "close")
    public LoginEnvironmentRegistry loginEnvironmentRegistry(LoginProperties properties,
                                                             SessionRedisFactory redisFactory,
                                                             Clock clock) {
        LoginEnvironmentFactory factory = new LoginEnvironmentFactory(redisFactory, clock);
        List<LoginEnvironment> created = new ArrayList<>();
        try {
            for (LoginProperties.Environment env : properties.environments()) {
                created.add(factory.create(env, properties));
            }
            return new LoginEnvironmentRegistry(created);
        } catch (RuntimeException e) {
            for (LoginEnvironment env : created) {
                try {
                    env.close();
                } catch (RuntimeException closeFailure) {
                    e.addSuppressed(closeFailure);
                }
            }
            throw e;
        }
    }
}
