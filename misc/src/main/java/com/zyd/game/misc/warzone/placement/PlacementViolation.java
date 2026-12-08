package com.zyd.game.misc.warzone.placement;

import java.util.Objects;

/**
 * 一条承载校验失败：原因码 + <b>可定位的细节</b>。
 *
 * <p>与 {@code WarZoneRuleViolation} 同形状：细节是字符串，因为不同原因码需要的定位信息不同
 * （拆组要组号与越界 zoneId，容量不足要组号与上限）。机器判断用 {@link #code()}，
 * 人读用 {@link #detail()}。
 *
 * @param code   原因码
 * @param detail 细节（必须包含组号 / 节点 id / 上限值中至少一个可定位信息）
 */
public record PlacementViolation(PlacementCode code, String detail) {

    public PlacementViolation {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(detail, "detail");
        if (detail.isBlank()) {
            throw new IllegalArgumentException("承载校验细节不能为空：code=" + code);
        }
    }

    @Override
    public String toString() {
        return code + ": " + detail;
    }
}
