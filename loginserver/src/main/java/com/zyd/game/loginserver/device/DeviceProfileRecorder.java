package com.zyd.game.loginserver.device;

/**
 * <b>登录期设备档案记录器</b>：指纹 → 关联 → 累计账号数。
 *
 * <h2>为什么 fail-open</h2>
 * 设备档案是旁路数据：它只影响后续分析与限流精度，不影响本次登录能否成功。
 * 存储抖动时吞掉异常并返回「未记录」，与风控信号采集的取舍一致
 * （信号可丢，玩家请求不能因此失败）。
 *
 * <h2>返回什么</h2>
 * {@link Outcome#accountCount()} 是该设备累计关联的账号数（含本次）。
 * 多账号共用一台设备在网吧/家庭共享下是正常的，所以这里<b>只出事实不给处置</b>：
 * 由限流与关联分析决定要不要提高验证等级。
 */
public final class DeviceProfileRecorder {

    /** 档案 TTL：与账号活跃周期同量级，过期后重新积累。 */
    public static final int DEFAULT_TTL_SECONDS = 30 * 24 * 3600;

    /**
     * 一次记录的结果。
     *
     * @param recorded     是否成功写入
     * @param newPair      是否是该设备-账号组合第一次出现
     * @param accountCount 该设备累计关联的账号数（失败时为 0）
     */
    public record Outcome(boolean recorded, boolean newPair, long accountCount) {

        static Outcome failed() {
            return new Outcome(false, false, 0);
        }
    }

    private final DeviceFingerprintService fingerprints;
    private final DeviceRegistry registry;
    private final int ttlSeconds;

    public DeviceProfileRecorder(DeviceFingerprintService fingerprints, DeviceRegistry registry) {
        this(fingerprints, registry, DEFAULT_TTL_SECONDS);
    }

    public DeviceProfileRecorder(DeviceFingerprintService fingerprints, DeviceRegistry registry, int ttlSeconds) {
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("ttlSeconds 必须为正：" + ttlSeconds);
        }
        this.fingerprints = java.util.Objects.requireNonNull(fingerprints, "fingerprints");
        this.registry = java.util.Objects.requireNonNull(registry, "registry");
        this.ttlSeconds = ttlSeconds;
    }

    /**
     * 记录一次登录。
     *
     * @param device   客户端上报的特征
     * @param accountId 账号 id；{@code <= 0} 时不记（还没有账号）
     * @return 记录结果；任何存储异常都变成 {@link Outcome#failed()}
     */
    public Outcome record(DeviceFingerprint device, long accountId) {
        if (accountId <= 0) {
            return Outcome.failed();
        }
        String deviceId = fingerprints.deviceIdOf(device);
        if (deviceId == null) {
            // 客户端什么都没报：不能把所有人算成同一台设备。
            return Outcome.failed();
        }
        try {
            boolean newPair = registry.markPair(deviceId, accountId, ttlSeconds);
            long count;
            if (newPair) {
                count = registry.increment(RedisDeviceRegistry.ACCOUNT_COUNT_PREFIX + deviceId, ttlSeconds);
            } else {
                // 已知关联不重复计数：否则同一账号重登一次就把它自己算成新号。
                count = registry.currentCount(RedisDeviceRegistry.ACCOUNT_COUNT_PREFIX + deviceId);
            }
            return new Outcome(true, newPair, count);
        } catch (RuntimeException e) {
            return Outcome.failed();
        }
    }
}
