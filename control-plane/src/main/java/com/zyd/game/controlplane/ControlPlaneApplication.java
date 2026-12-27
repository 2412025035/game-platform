package com.zyd.game.controlplane;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * 合服单元归属控制面（M1）：独立轻量服务，不承载玩家流量。
 *
 * <p>只暴露 {@code /control/units/**}（默认绑定 127.0.0.1，由内部网络/网关放行）：
 * 对资源库 {@code game_unit_lease} 做条件更新与审计；数据面（游戏服）仍是
 * {@code DRAINING → FLUSHED} 的唯一写入者。
 */
@SpringBootApplication
public class ControlPlaneApplication {

    public static void main(String[] args) {
        SpringApplication.run(ControlPlaneApplication.class, args);
    }
}
