package com.zyd.game.gm.api;

import java.time.Instant;
import java.util.List;

/**
 * GM 自身的身份与运行环境快照。
 *
 * <p><b>为什么要有这个接口</b>：排障时第一件要确认的事是「我连的是哪个构建、哪个 JDK」。
 * 只靠页面标题或部署包名判断会出错（容器里跑的是上一版镜像时，页面看起来完全一样）。
 * 因此把它做成机器可读的 JSON，运维脚本与人工都能用同一份来源核对。
 *
 * <p><b>不包含什么</b>：不含主机名、内网地址、数据库连接串、token。
 * 这些属于「排查线索」，走日志与部署系统，不通过 HTTP 返回给浏览器。
 *
 * <p><b>不可变</b>：记录在启动时生成一次，请求之间不变化。
 *
 * @param name        应用名，固定 {@code gm}
 * @param version     构建版本，来自 Maven 的 {@code project.version}（资源过滤注入）
 * @param jdk         JVM 的 {@code java.version}
 * @param slf4jVersion SLF4J 实现的版本；必须是 2.x，否则说明依赖被父层旧钉值压住了
 * @param springVersion Spring Framework 的版本，用于确认跑的是哪一代框架
 * @param startedAt   进程启动的 UTC 时刻
 * @param roles       当前认证会话的 authorities；供界面隐藏无权使用的写操作
 */
public record GmInfo(
        String name,
        String version,
        String jdk,
        String slf4jVersion,
        String springVersion,
        Instant startedAt,
        List<String> roles) {

    public GmInfo {
        roles = roles == null ? List.of() : List.copyOf(roles);
    }
}
