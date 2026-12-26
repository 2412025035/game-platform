package com.zyd.game.rpc.account;

/**
 * 选服解析的明确结论。线格式使用 {@link #wireId()}，禁止用 ordinal。
 *
 * <p>{@code OK} 之外都是「未创建/未解析用户」的可预期业务拒绝；基础设施故障与
 * 数据不一致仍走 RPC FAILED，不能伪装成玩家可见的区服状态。
 */
public enum UserResolveOutcome {
    OK(1),
    ZONE_NOT_FOUND(2),
    ZONE_CLOSED(3),
    ZONE_FULL(4),
    ZONE_MIGRATING(5),
    ZONE_DISABLED(6),
    /**
     * 新建角色时命中区服累计注册人数上限；已有角色登录不受影响。
     */
    ZONE_REGISTER_LIMIT(7);

    private final int wireId;

    UserResolveOutcome(int wireId) {
        this.wireId = wireId;
    }

    public int wireId() {
        return wireId;
    }

    public static UserResolveOutcome fromWireId(int wireId) {
        for (UserResolveOutcome value : values()) {
            if (value.wireId == wireId) {
                return value;
            }
        }
        throw new IllegalArgumentException("未知的 user.resolveOrCreate outcome：" + wireId);
    }
}
