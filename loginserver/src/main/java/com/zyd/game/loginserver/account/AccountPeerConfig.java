package com.zyd.game.loginserver.account;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zyd.game.loginserver.LoginProperties;

/**
 * 账号契约的装配。
 *
 * <p><b>配了对端才装配真实实现</b>（{@code login.account.peer}）。没配时用
 * {@link MissingAccountService}：调用即抛，控制器折成 503 并说明缺什么
 * —— 不返回假 id，也不放行登录。
 *
 * <p>为什么不是「默认连本机」：默认地址会让一个漏配的部署把请求发到错误的地方，
 * 而错误的表现是「登进了另一个环境」。
 */
@Configuration
public class AccountPeerConfig {

    @Bean
    @Qualifier("accountService")
    public AccountService configuredAccountService(LoginProperties properties) {
        return peerService(properties);
    }

    /**
     * 实名端口：与账号解析共用同一个对端配置与同一个实现实例（{@link PeerAccountService}
     * 同时实现两个端口）。没配对端时 {@link #configuredAccountService} 已返回
     * {@link MissingAccountService}，这里单独给出说明实名缺什么的实现。
     */
    @Bean
    @Qualifier("idCardService")
    public IdCardService configuredIdCardService(LoginProperties properties) {
        AccountService account = peerService(properties);
        return account instanceof PeerAccountService peer ? peer : new MissingIdCardService();
    }

    private static AccountService peerService(LoginProperties properties) {
        LoginProperties.Account account = properties.account();
        if (account == null || account.peer() == null || account.peer().isBlank()) {
            return new MissingAccountService();
        }
        int colon = account.peer().lastIndexOf(':');
        if (colon <= 0 || colon == account.peer().length() - 1) {
            throw new IllegalStateException("login.account.peer 必须是 host:port，实际：" + account.peer());
        }
        String host = account.peer().substring(0, colon);
        int port = Integer.parseInt(account.peer().substring(colon + 1));
        return new PeerAccountService(host, port, account.deadlineMs(), account.token());
    }
}
