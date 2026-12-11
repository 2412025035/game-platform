package com.zyd.game.loginserver;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 登录网关的组合根：只做装配与启动，不放业务判断。
 *
 * <p><b>定位</b>：对外 HTTP 入口（渠道鉴权 → 选服 → 签发会话凭证 → 写 Redis）。
 * 账号与用户状态的<b>写入</b>不在本进程：它们属于游戏服（{@code mainserver}）。
 * 本进程只签发会话、写会话 Redis，并通过内部契约请求「解析或创建」。
 *
 * <p><b>启动期不连游戏服</b>：与 GM 同一理由 —— 游戏服没起来时，
 * 运维看到的应该是「网关起了，但对端不可达」，而不是「网关崩了」。
 */
@SpringBootApplication
public class LoginApplication {

    public static void main(String[] args) {
        SpringApplication.run(LoginApplication.class, args);
    }
}
