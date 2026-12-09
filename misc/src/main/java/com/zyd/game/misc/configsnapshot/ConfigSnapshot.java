package com.zyd.game.misc.configsnapshot;

/**
 * <b>一份内容表快照</b>：数据库里的一行（{@code config_snapshot}）。
 *
 * <p><b>行是不可变的</b>：同一 {@code (env, snapshotId)} 的内容永远相同（{@code snapshotId}
 * 就是内容的清单哈希）。「回滚」不是改内容，而是把生效指针指回旧行。
 *
 * <p><b>并发</b>：不可变（{@code content} 按约定由调用方在构造后不再修改）。
 *
 * @param env         环境（dev/test/prod）
 * @param snapshotId  清单哈希（64 位十六进制）；同时是业务身份
 * @param content     快照内容（zip：{@code manifest.jsonl} + 各表 json）
 * @param bytes       内容字节数
 * @param operator    上传者（GM 账号）
 * @param reason      上传原因/工单号（可为空串）
 * @param createdAtMs 上传时刻（epoch 毫秒）
 * @param active      是否是当前生效版本
 */
public record ConfigSnapshot(String env, String snapshotId, byte[] content, int bytes,
                             String operator, String reason, long createdAtMs, boolean active) {

    public ConfigSnapshot {
        if (env == null || env.isBlank()) {
            throw new IllegalArgumentException("环境名不能为空");
        }
        if (snapshotId == null || snapshotId.length() != 64) {
            throw new IllegalArgumentException("snapshotId 必须是 64 位十六进制：" + snapshotId);
        }
        if (content == null) {
            throw new IllegalArgumentException("content 不能为 null：" + snapshotId);
        }
        if (bytes < 0) {
            throw new IllegalArgumentException("bytes 不能为负：" + snapshotId);
        }
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("operator 不能为空：" + snapshotId);
        }
    }

    /** 快照标识的前 12 位（日志与页面展示用；与游戏服日志里的 {@code snapshot=} 对齐）。 */
    public String shortId() {
        return snapshotId.substring(0, 12);
    }
}
