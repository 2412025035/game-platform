package com.zyd.game.gm;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * GM 管理端的组合根：只做装配与启动，不放业务判断。
 *
 * <p><b>定位</b>：独立进程（不是游戏服里的一个 servlet）。它管理操作员身份、
 * 权限范围、预览审批与操作记录；用户库存、会话、区服状态这些业务事实
 * 仍然只由游戏服回答，GM 通过 RPC 请求它们，不直连用户库。
 *
 * <p><b>本类的边界</b>：启动流程里不做任何远程调用。理由是可观测性 ——
 * 若启动期就同步连游戏服，游戏服没起来会让 GM 起不来，运维看到的是
 * 「GM 崩了」而不是「游戏服不可达」，两者要修的东西完全不同。
 * 可达性由 {@code /actuator/health} 的后续探针与页面上的节点状态体现。
 *
 * <p><b>并发约定</b>：Spring 上下文启动完成后，本类不持有可变状态；
 * 请求间的状态归各 controller/service，按需要自行声明线程边界。
 */
@SpringBootApplication
public class GmApplication {

    public static void main(String[] args) {
        SpringApplication.run(GmApplication.class, args);
    }
}
