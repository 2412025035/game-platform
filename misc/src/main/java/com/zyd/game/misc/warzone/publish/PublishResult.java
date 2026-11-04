package com.zyd.game.misc.warzone.publish;

import java.util.Objects;

/**
 * 一次发布的结果：<b>成功/冲突</b> + 当前修订号。
 *
 * <p><b>为什么冲突要带回「当前修订」</b>：调用方拿到冲突后需要重新读一遍再合并；
 * 只回「冲突了」会让它再查一次，而那次查询与本次冲突之间可能又有别人发布 —— 多一轮循环。
 *
 * @param published  是否真的写入（{@code false} = 冲突或幂等命中）
 * @param revision   写入成功时的修订号；冲突时为<b>当前</b>修订号（供调用方重读）
 * @param snapshotVersion 写入成功时的快照版本；冲突时为 0
 * @param reason     结果原因（人可读；成功时可为 {@code "ok"}）
 */
public record PublishResult(boolean published, long revision, long snapshotVersion, String reason) {

    public PublishResult {
        Objects.requireNonNull(reason, "reason");
    }

    public static PublishResult published(long revision, long snapshotVersion) {
        return new PublishResult(true, revision, snapshotVersion, "ok");
    }

    public static PublishResult conflict(long currentRevision, String reason) {
        return new PublishResult(false, currentRevision, 0L, reason);
    }

    public static PublishResult idempotent(long revision, long snapshotVersion) {
        return new PublishResult(false, revision, snapshotVersion, "内容与当前版本相同（幂等命中，不产生新版本）");
    }
}