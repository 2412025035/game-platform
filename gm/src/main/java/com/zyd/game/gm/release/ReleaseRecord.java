package com.zyd.game.gm.release;

import java.util.List;

/**
 * 一次服务端发布（一次发布 = 一个新 {@code release_group}）的持久化状态。
 *
 * <p>字段与 M3 §4.1 的控制面表 {@code release_state} 同口径：
 * {@code id / groupId / state / stepIndex / targetUnitsJson / targetShardsJson / operator / ts}，
 * 另加旧组、构建/配置版本与客户端门槛，供灰度看板与回滚使用。
 *
 * @param id             发布 id（单调递增，重启后从已有记录推导）
 * @param releaseGroup   新发布组名（指标标签 / 路由目标组）
 * @param previousGroup  旧发布组名（回滚目标）
 * @param build          新组构建标识（buildDigest / 镜像 tag 等）
 * @param configVersion  新组配置版本
 * @param minClientAsset 登录期客户端资源最低 buildId（空 = 不要求）
 * @param minClientVersion 登录期客户端最低版本（空 = 不要求）
 * @param state          当前状态
 * @param stepIndex      档位：0 未扩量，1/2/3 = 5%/25%/50%，4 = 全量
 * @param targetUnits    声明要切换的游戏服单元（zoneUnitId 列表）
 * @param targetShards   声明要切换的跨服分片（shard 标识列表）
 * @param switchedUnits  已切到新组的单元（按切换顺序；回滚后清空）
 * @param switchedShards 已切到新组的分片（按切换顺序；回滚后清空）
 * @param operator       最近一次操作者
 * @param reason         最近一次操作原因
 * @param epoch          逻辑代次：每次目标切换/回滚 +1（控制面 M1 落地后对应真实 OwnerEpoch）
 * @param createdAtMs    创建时刻
 * @param updatedAtMs    最近一次状态变化时刻
 */
public record ReleaseRecord(long id, String releaseGroup, String previousGroup, String build,
                            String configVersion, String minClientAsset, String minClientVersion,
                            ReleaseState state, int stepIndex, List<Integer> targetUnits,
                            List<String> targetShards, List<Integer> switchedUnits,
                            List<String> switchedShards, String operator, String reason, long epoch,
                            long createdAtMs, long updatedAtMs) {

    public static final String DEFAULT_PREVIOUS_GROUP = "default";

    public ReleaseRecord {
        releaseGroup = safe(releaseGroup);
        previousGroup = previousGroup == null || previousGroup.isBlank()
                ? DEFAULT_PREVIOUS_GROUP : previousGroup.trim();
        build = safe(build);
        configVersion = safe(configVersion);
        minClientAsset = safe(minClientAsset);
        minClientVersion = safe(minClientVersion);
        state = state == null ? ReleaseState.PREPARE : state;
        if (stepIndex < 0 || stepIndex > ReleaseStateMachine.PROMOTE_STEP_INDEX) {
            throw new IllegalArgumentException("stepIndex 越界：" + stepIndex);
        }
        targetUnits = targetUnits == null ? List.of() : List.copyOf(targetUnits);
        targetShards = targetShards == null ? List.of() : List.copyOf(targetShards);
        switchedUnits = switchedUnits == null ? List.of() : List.copyOf(switchedUnits);
        switchedShards = switchedShards == null ? List.of() : List.copyOf(switchedShards);
        operator = safe(operator);
        reason = safe(reason);
    }

    /** 当前档位占比（0/5/25/50/100）。 */
    public int stepPercent() {
        return ReleaseStateMachine.percentageForStep(stepIndex);
    }

    /** 是否终态。 */
    public boolean terminal() {
        return state.terminal();
    }

    /** 是否还有未切换的目标。 */
    public boolean hasPendingTargets() {
        return switchedUnits.size() < targetUnits.size()
                || switchedShards.size() < targetShards.size();
    }

    private static String safe(String value) {
        return value == null ? "" : value.trim();
    }
}
