package com.zyd.game.gameserver.user;

import com.zyd.game.gameserver.zone.LocalEndpoint;

/**
 * 「本机地址」在 <b>user 模块</b>的缓存：初始化时取一次，供 {@code UserLocationInfo} 写用户位置用。
 *
 * <p><b>为什么读 {@link LocalEndpoint}</b>：{@code Host} 与 {@code TCPSeverPort} 的唯一出处是
 * {@code zone/LocalEndpoint}（读应用侧 {@code AppConfig}）。登录主路径
 * （{@code doRegisterLocal} → {@code UserLocationInfo.getCurrentUserLocation()} → 本类）
 * 会读它，所以这里只做缓存，<b>不新增第二处拼接</b> —— 两处拼接迟早有一处漏改，
 * 而漏改的表现是「用户位置写错机器」。
 *
 * <p><b>为什么仍然缓存</b>：{@code init()} 一次、{@code destroy()} 置空，与模块生命周期一致；
 * 它只在登录路径上被读，而配置在进程内不变，所以缓存不引入「读到旧值」的风险。
 * 需要最新值时调 {@link #getHostPort4RequestExecutor()}（它每次都重新取）。
 *
 * <p><b>并发</b>：{@code hostPort} 不是 volatile —— 写入只发生在扩展 {@code init()}（生命周期线程，
 * 早于任何会话），读发生在会话 lane 上；两者之间有引擎启动的 happens-before（同一线程启动传输）。
 * 这是刻意不加同步：本模块禁用 {@code synchronized}，而为一次性发布加锁没有收益。
 */
class HostPortConfig {
    static final HostPortConfig INSTANCE = new HostPortConfig();
    private String hostPort;

    void init() {
        this.hostPort = getHostPort4RequestExecutor();
    }

    void destroy() {
        this.hostPort = null;
    }

    public String getHostPort() {
        return hostPort;
    }

    static String getHostPort4RequestExecutor() {
        return LocalEndpoint.hostPort();
    }

    static String convertHostPortWhenGetFromGlobalZoneConfig(String input) {
        return input;
    }
}
