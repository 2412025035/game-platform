package com.zyd.game.risk;

/**
 * <b>快照键规范</b>：决策面（GM）写、执行面（游戏服）轮询读，两边的键必须逐字一致。
 *
 * <p>键按分组隔离（D4）：{@code risk:snapshot:{group}}。分组是区服 / 灰度组名，
 * 一组规则的变化不会波及另一组；不分组时用 {@link #DEFAULT_GROUP}。
 *
 * <p>为什么集中在这里：写方与读方是两个进程、两个模块，键名只能有一份定义，
 * 否则一边改名另一边会静默读不到（读不到 = 全放行，是最危险的失败方式）。
 */
public final class RiskSnapshotKeys {

    /** 键前缀：完整键为 {@value #PREFIX}{@code <group>}。 */
    public static final String PREFIX = "risk:snapshot:";

    /** 默认分组。 */
    public static final String DEFAULT_GROUP = "default";

    private RiskSnapshotKeys() {
    }

    /**
     * 某个分组的完整键。
     *
     * @param group 分组（空白取默认组）
     */
    public static String key(String group) {
        String normalized = group == null || group.isBlank() ? DEFAULT_GROUP : group.trim();
        return PREFIX + normalized;
    }
}
