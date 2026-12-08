package com.zyd.game.misc.warzone.placement;

import java.util.Objects;

/**
 * 一个逻辑战区的<b>定位三元组</b>：用途 + 战区版本 + 组号。
 *
 * <p><b>为什么不直接用 {@code WarZoneRef}</b>：{@code WarZoneRef} 用 {@code periodKey} 标识周期，
 * 那是内层分片的口径；外层承载按 {@code snapshotVersion} 绑版本（同一期可能因重发产生多个版本）。
 * 两者混用会让「上一期」与「上一版」被当成同一件事。
 *
 * @param purpose         用途
 * @param snapshotVersion 绑定的战区快照版本
 * @param groupIndex      组号
 */
public record ShardKey(String purpose, long snapshotVersion, int groupIndex) {

    public ShardKey {
        Objects.requireNonNull(purpose, "purpose");
        if (purpose.isBlank()) {
            throw new IllegalArgumentException("purpose 不能为空");
        }
        if (snapshotVersion <= 0) {
            throw new IllegalArgumentException("snapshotVersion 必须为正：" + snapshotVersion);
        }
        if (groupIndex < 0) {
            throw new IllegalArgumentException("groupIndex 不能为负：" + groupIndex);
        }
    }
}
