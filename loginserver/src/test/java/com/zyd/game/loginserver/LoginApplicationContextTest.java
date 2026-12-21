package com.zyd.game.loginserver;

import java.time.Clock;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zyd.game.loginserver.account.AccountService;
import com.zyd.game.loginserver.account.IdCardService;
import com.zyd.game.loginserver.channel.ChannelVerifier;
import com.zyd.game.loginserver.channel.PassthroughChannelVerifier;
import com.zyd.game.loginserver.session.SessionTokens;
import com.zyd.game.loginserver.testsupport.FakeRedisNode;
import com.zyd.game.loginserver.zone.ZoneDirectory;
import com.zyd.game.rpc.account.AccountResolveReply;
import com.zyd.game.rpc.account.AuthIdCardOutcome;
import com.zyd.game.rpc.account.AuthIdCardReply;
import com.zyd.game.rpc.account.UserResolveReply;
import com.zyd.game.rpc.account.UserResolveRequest;
import com.zyd.game.rpc.account.UserRolesReply;
import com.zyd.game.rpc.account.UserRolesRequest;

import static org.assertj.core.api.Assertions.assertThat;

/** 完整组合根必须能启动；防止一个实现两个端口时出现 Bean 二义性。 */
class LoginApplicationContextTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withAllowBeanDefinitionOverriding(true)
            .withUserConfiguration(LoginApplication.class, Stubs.class, TestRedisConfig.class)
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
                    "login.zones[0].open=true",
                    "management.health.defaults.enabled=false",
                    "spring.main.allow-bean-definition-overriding=true");

    @Test
    void contextStartsWithBothAccountPorts() {
        runner.run(context -> assertThat(context).hasNotFailed());
    }

    @Configuration(proxyBeanMethods = false)
    static class TestRedisConfig {
        @Bean
        com.zyd.game.redis.RedisNode sessionRedisNode() {
            return new FakeRedisNode();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Stubs {

        @Bean
        ChannelVerifier channelVerifier() {
            return new PassthroughChannelVerifier();
        }

        @Bean
        AccountService accountService() {
            return new AccountService() {
                @Override
                public AccountResolveReply resolveOrCreateAccount(String p, int c, String t) {
                    return new AccountResolveReply(100, false, false, false);
                }

                @Override
                public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                    return UserResolveReply.ok(7, false, 18, 18, "127.0.0.1:16021");
                }

                @Override
                public UserRolesReply listRoles(UserRolesRequest request) {
                    return new UserRolesReply(java.util.List.of());
                }
            };
        }

        @Bean
        IdCardService idCardService() {
            return request -> new AuthIdCardReply(AuthIdCardOutcome.OK, true);
        }
    }
}
