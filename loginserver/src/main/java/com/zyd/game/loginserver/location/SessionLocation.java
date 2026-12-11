package com.zyd.game.loginserver.location;

/**
 * 登录位置的<b>线上格式</b>：{@code zoneUnitId_zoneId_hostPort}。
 *
 * <p><b>为什么不能简化</b>：这是 Redis 里的既有数据，游戏服、GM、跨服都按这个格式解析
 * （见 mainserver 的 {@code SessionHelper#registerUserLocation}）。少写一段的表现是
 * 别的进程读到 {@code hostPort = null}，而登录本身看起来是成功的。
 *
 * <p><b>为什么单独成类</b>：格式是一条硬契约，测试要能逐字节断言，
 * 而不是散在调用点里拼字符串。
 *
 * @param zoneUnitId 合服单元 id
 * @param zoneId     逻辑区服 id
 * @param hostPort   对外地址 {@code host:port}
 */
public record SessionLocation(int zoneUnitId, int zoneId, String hostPort) {

    public SessionLocation {
        if (zoneUnitId <= 0) {
            throw new IllegalArgumentException("zoneUnitId 必须为正：" + zoneUnitId);
        }
        if (zoneId <= 0) {
            throw new IllegalArgumentException("zoneId 必须为正：" + zoneId);
        }
        if (hostPort == null || hostPort.isBlank() || hostPort.indexOf(':') <= 0) {
            throw new IllegalArgumentException("hostPort 必须是 host:port：" + hostPort);
        }
    }

    /** 写入 Redis 的值；{@code sloc_} 与 {@code sploc_} 两个键写同一份。 */
    public String redisValue() {
        return zoneUnitId + "_" + zoneId + "_" + hostPort;
    }

    @Override
    public String toString() {
        return redisValue();
    }
}
