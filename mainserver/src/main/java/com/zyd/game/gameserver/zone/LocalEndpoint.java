package com.zyd.game.gameserver.zone;

import com.zyd.game.gameserver.config.AppConfig;

/**
 * 「本进程对外声明的地址」：{@code Host} + {@code TCPSeverPort}（两个键都在
 * {@code msWorkspaceConfig.xml} 的 {@code <KeyValueBatch>} 里）。
 *
 * <p><b>为什么单独一个类</b>：这两个值有两处用途，语义不同 ——
 * <ul>
 *   <li>{@code ZoneManager.heartBeat()} 把它们写进 {@code ZoneState}（「我在哪、我在线多少人」）；</li>
 *   <li>{@code HostPortConfig} 把它交给 {@code UserLocationInfo}，随「用户在哪台机」写进
 *       Redis（{@code SessionHelper.registerUserLocation}）—— 这条在登录主路径上。</li>
 * </ul>
 * 两处必须永远一致：差一位端口，心跳写进去的地址就与用户位置里记的地址不同，
 * 现象是「服务在跑、区服却显示离线」。所以读取与默认值只写在这里一处。
 *
 * <p><b>2026-12-02 起它不再参与「哪些区服属于本机」的判断</b>：归属改由
 * {@code ZoneResource.NodeId} 决定（{@code LocalZoneMatcher#byNodeId}）。
 * 旧口径「本机 {@code Host:Port} 与库里 {@code HostPort4MainServer} 逐字比较」已删除 ——
 * 换机器/改端口曾让一个区服都不属于本机（登录回 {@code PARAM_ERROR(101)}，日志干净）。
 *
 * <p><b>为什么读应用侧 {@link AppConfig}</b>：本类在基础设施最前面就被用到（{@code ZoneManager}
 * 的静态初始化），那时引擎还没起来 —— 读任何引擎侧门面都会 NPE
 * （2026-10-30 实测：一处让静态初始化抛 {@code ExceptionInInitializerError}，
 * 另一处让心跳任务每轮打一条 ERROR）。
 *
 * <p><b>缺键行为</b>：{@code TCPSeverPort} 缺失时取 {@value #DEFAULT_TCP_PORT}，
 * 与外部侧 {@code KeyValueBatchConfig} 的默认值一致（缺键时行为不变）；
 * {@code Host} 缺失时为 {@code null}（外部侧同样如此）。
 *
 * <p><b>并发</b>：无状态，只转发到 {@link AppConfig} 的不可变快照；可被调度线程并发调用。
 *
 * <p><b>为什么是 public</b>：`user` 包（{@code HostPortConfig}）也要读同一对值。原先它是包内可见，
 * 于是 `user` 包只能各自拼一遍 —— 那正是「两处取不同来源」的温床（见上面的说明）。
 * 这里刻意<b>只放宽可见性、不加新的读取入口</b>：仍然只有 {@link #host()} / {@link #port()} /
 * {@link #hostPort()} 三个方法能碰到这两个键。
 */
public final class LocalEndpoint {

    /** 外部侧 {@code KeyValueBatchConfig} 对 {@code TCPSeverPort} 的默认值。 */
    static final int DEFAULT_TCP_PORT = 61234;

    private LocalEndpoint() {
    }

    public static String host() {
        return AppConfig.get("Host");
    }

    public static int port() {
        String value = AppConfig.get("TCPSeverPort");
        return value == null ? DEFAULT_TCP_PORT : Integer.parseInt(value);
    }

    /** {@code Host:Port}（心跳 / 用户位置用；<b>不参与</b>区服归属判断）。 */
    public static String hostPort() {
        return String.format("%s:%s", host(), port());
    }
}
