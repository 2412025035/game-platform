package com.zyd.game.loginserver;

import com.zyd.game.loginserver.env.LoginEnvironmentRegistry;
import com.zyd.game.loginserver.testsupport.FakeRedisNode;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 完整组合根必须能启动；覆盖缺省单环境与多环境配置绑定/会话 Redis 隔离。
 */
class LoginApplicationContextTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withAllowBeanDefinitionOverriding(true)
            .withUserConfiguration(LoginApplication.class, TestRedisConfig.class)
            .withPropertyValues(
                    "login.redis.name=session",
                    "login.redis.host=127.0.0.1",
                    "login.redis.port=6379",
                    "login.session.ttl-seconds=3600",
                    "login.account.peer=127.0.0.1:16210",
                    "login.account.deadline-ms=1000",
                    "login.channel.platforms.sdk.url=http://127.0.0.1:1/verify",
                    "login.zones[0].zone-id=18",
                    "login.zones[0].zone-unit-id=18",
                    "login.zones[0].name=test",
                    "login.zones[0].host-port=127.0.0.1:16021",
                    "login.zones[0].peer=127.0.0.1:16021",
                    "login.zones[0].open=true",
                    "management.health.defaults.enabled=false",
                    "spring.main.allow-bean-definition-overriding=true");

    @Test
    void contextStartsWithDefaultSingleEnvironment() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            LoginEnvironmentRegistry registry = context.getBean(LoginEnvironmentRegistry.class);
            assertThat(registry.all()).hasSize(1);
            assertThat(registry.all().get(0).id()).isEqualTo(1);
        });
    }

    @Test
    void contextBindsMultipleEnvironmentsWithRedisOverride() {
        runner.withPropertyValues(
                        "login.environments[0].id=1",
                        "login.environments[1].id=2",
                        "login.environments[1].redis.name=session",
                        "login.environments[1].redis.host=127.0.0.1",
                        "login.environments[1].redis.port=6379",
                        "login.environments[1].redis.database=1",
                        "login.environments[1].redis.maxTotal=8",
                        "login.environments[1].redis.maxIdle=4",
                        "login.environments[1].redis.maxWaitMillis=1000",
                        "login.environments[1].redis.connectionTimeoutMs=1000",
                        "login.environments[1].redis.soTimeoutMs=1000")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    LoginEnvironmentRegistry registry = context.getBean(LoginEnvironmentRegistry.class);
                    assertThat(registry.all()).hasSize(2);
                    assertThat(registry.find(1)).isPresent();
                    assertThat(registry.find(2)).isPresent();
                    assertThat(registry.find(2).orElseThrow().properties().redis().database()).isEqualTo(1);
                    assertThat(registry.find(2).orElseThrow().properties().zones()).hasSize(1);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class TestRedisConfig {
        @Bean
        com.zyd.game.loginserver.env.SessionRedisFactory sessionRedisFactory() {
            return (envId, redis) -> new FakeRedisNode();
        }
    }
}
