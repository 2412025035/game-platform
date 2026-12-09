package com.zyd.game.misc.configsnapshot;

import java.util.Optional;

/**
 * <b>快照发布存储</b>：写只由 GM 调，读由游戏服调。
 *
 * <h2>为什么把「生效指针」做成独立方法</h2>
 * 「哪一份生效」是一个<b>跨行的原子事实</b>：切到新版本必须同时把旧的置 0。
 * 拆成「先清空再置 1」会在两步之间留下「没有生效版本」的窗口，而那时游戏服刚好重启就会读不到。
 * 所以它只有一个入口，实现用<b>单条条件 UPDATE</b>完成切换。
 *
 * <p><b>并发</b>：实现必须线程安全（GM 可能并发点两次；游戏服多线程读）。
 */
public interface ConfigSnapshotStore {

    /**
     * 当前生效的快照。
     *
     * @param env 环境
     * @return 空 = 该环境还没有任何生效快照（<b>这是正常的初始状态</b>，不是错误）
     */
    Optional<ConfigSnapshot> active(String env);

    /**
     * 按标识取快照（内容可能很大，只在热更与回滚时用）。
     *
     * @param env        环境
     * @param snapshotId 清单哈希
     * @return 空 = 这个环境里没有这份快照
     */
    Optional<ConfigSnapshot> bySnapshotId(String env, String snapshotId);

    /**
     * 保存一份快照（行不可变：同 {@code snapshotId} 重复上传视为幂等，不改内容）。
     *
     * @param env         环境
     * @param snapshotId  清单哈希
     * @param content     快照 zip
     * @param operator    上传者
     * @param reason      原因/工单号（可为空串）
     * @param createdAtMs 上传时刻
     */
    void save(String env, String snapshotId, byte[] content, String operator, String reason,
              long createdAtMs);

    /**
     * 把生效指针切到指定快照（同一环境只留一个生效版本）。
     *
     * @param env        环境
     * @param snapshotId 目标快照
     * @return {@code true} = 切换完成；{@code false} = 该环境里没有这份快照
     */
    boolean activate(String env, String snapshotId);
}
