package com.zyd.game.misc.warzone.placement;

import java.util.Objects;

/**
 * 承载方案发布的结论（与 {@code PublishResult} 同形状：冲突是<b>正常返回</b>，不是异常）。
 *
 * @param published        是否真的写入了新版本
 * @param revision         写后的修订号；冲突时为<b>当前</b>修订号（调用方据此重读再合并）
 * @param placementVersion 成功时为分配到的版本；幂等命中时为已有版本；冲突时为 0
 * @param reason           人可读说明（幂等命中 / 冲突 / 强改要求）
 */
public record PlacementPublishResult(boolean published, long revision, long placementVersion, String reason) {

    public PlacementPublishResult {
        Objects.requireNonNull(reason, "reason");
    }

    public static PlacementPublishResult published(long revision, long placementVersion) {
        return new PlacementPublishResult(true, revision, placementVersion, "ok");
    }

    public static PlacementPublishResult idempotent(long revision, long placementVersion) {
        return new PlacementPublishResult(false, revision, placementVersion, "内容与当前版本相同，未产生新版本");
    }

    public static PlacementPublishResult conflict(long currentRevision, String reason) {
        Objects.requireNonNull(reason, "reason");
        return new PlacementPublishResult(false, currentRevision, 0L, reason);
    }
}
