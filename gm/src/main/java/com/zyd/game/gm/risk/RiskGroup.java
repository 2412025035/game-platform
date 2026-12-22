package com.zyd.game.gm.risk;

/**
 * <b>风控分组</b>（灰度组 / 规则分组）：写进处置与申诉流水，供看板按组统计。
 *
 * <p>与 {@code loginserver} 的 {@code canaryGroup} / {@code risk:snapshot:{group}} 同一个口径。
 * 分组名只允许安全字符（它会进 SQL 查询条件与日志），空白一律归一为 {@link #DEFAULT}。
 *
 * @param name 组名
 */
public record RiskGroup(String name) {

    /** 默认组（未启用灰度 / 未指定分组）。 */
    public static final RiskGroup DEFAULT = new RiskGroup("default");

    public static final int MAX_LENGTH = 32;

    public RiskGroup {
        if (name == null || name.isBlank()) {
            name = DEFAULT.name;
        } else {
            name = name.trim();
        }
        if (!name.matches("[A-Za-z0-9_.-]{1," + MAX_LENGTH + "}")) {
            throw new IllegalArgumentException("风控分组名非法（需要 [A-Za-z0-9_.-]{1," + MAX_LENGTH
                    + "}）：" + name);
        }
    }

    /** 可空输入 → 默认组（控制器请求体经常是可选字段）。 */
    public static RiskGroup of(String name) {
        return name == null || name.isBlank() ? DEFAULT : new RiskGroup(name);
    }
}
