package com.zyd.game.paymentserver;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * 支付入口的组合根：只做装配与启动，不放业务判断。
 *
 * <p><b>定位</b>：对外 HTTP 入口（收回调 → 验签 → 幂等落账 → 投递发货 → 对账）。
 * 玩家资产的写入不在本进程：它属于用户所有者（{@code mainserver}），
 * 本进程只写订单账本（{@code platform_pay}），并通过 {@code server-rpc} 的
 * {@code user.pay.deliver} 请求发货。
 *
 * <p><b>启动期不连游戏服</b>：与登录网关同一理由 —— 游戏服没起来时，
 * 运维看到的应该是「支付入口起了，但对端不可达」，而不是「支付入口崩了」。
 * 回调仍然可以落账，只是发货会停在 {@code CREATED}/{@code UNKNOWN} 等对账推进。
 */
@SpringBootApplication
@EnableConfigurationProperties(PayProperties.class)
public class PayApplication {

    public static void main(String[] args) {
        SpringApplication.run(PayApplication.class, args);
    }
}
