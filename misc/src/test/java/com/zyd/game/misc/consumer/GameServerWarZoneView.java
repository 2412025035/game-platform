package com.zyd.game.misc.consumer;

import java.util.Objects;

import com.zyd.game.misc.warzone.WarZoneNotPublishedException;
import com.zyd.game.misc.warzone.WarZoneQuery;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneSnapshot;

/**
 * 游戏服视角：<b>按 zoneId 查归属，不在每个节点自行重算</b>。
 *
 * <p><b>为什么要「加载一次之后只用本地那份」</b>：如果每次查归属都调 {@code snapshotFor(atMs)}，
 * 那么两次查询之间若发生发布，同一次活动里就会出现两个版本 —— 而活动自己并不知道。
 * 这里的做法是显式的 {@link #load(long)} + {@link #warZoneOf(int)}，
 * 「用哪个版本」变成一个可见的调用点，而不是藏在每次查询里。
 *
 * <p><b>未加载时拒绝回答</b>：抛 {@link IllegalStateException} 而不是返回 null ——
 * 「没加载」和「这个服被排除」是两件完全不同的事，混在一起会让路由把玩家送去错误的地方
 * （任务书 §8.5 的 NOT_READY）。
 *
 * <p><b>并发</b>：{@code snapshot} 是 volatile 的不可变引用，加载与查询可以并发；
 * 查询不需要锁，也不会看到半份快照（快照本身不可变）。
 */
public final class GameServerWarZoneView {

    private final String purpose;
    private final WarZoneQuery query;

    private volatile WarZoneSnapshot snapshot;

    public GameServerWarZoneView(String purpose, WarZoneQuery query) {
        this.purpose = Objects.requireNonNull(purpose, "purpose");
        this.query = Objects.requireNonNull(query, "query");
    }

    /**
     * 加载 {@code atMs} 时刻生效的版本。
     *
     * @throws WarZoneNotPublishedException 该时刻没有可用版本（此时视图保持原状，不会变成「空视图」）
     */
    public WarZoneSnapshot load(long atMs) {
        WarZoneSnapshot loaded = query.snapshotFor(purpose, atMs);
        this.snapshot = loaded;
        return loaded;
    }

    /** 已加载的版本号；未加载时返回 0（调用方据此判断「还没准备好」）。 */
    public long loadedVersion() {
        WarZoneSnapshot current = snapshot;
        return current == null ? 0L : current.snapshotVersion();
    }

    /** 已加载快照的内容摘要；未加载时返回 {@code null}。 */
    public String loadedDigest() {
        WarZoneSnapshot current = snapshot;
        return current == null ? null : current.digest();
    }

    /**
     * 某个服的战区归属。
     *
     * @return 战区身份；该服被排除时返回 {@code null}（合法结果，预览里有原因）
     * @throws IllegalStateException 尚未 {@link #load(long)}
     */
    public WarZoneRef warZoneOf(int zoneId) {
        return requireLoaded().warZoneOf(zoneId);
    }

    /** 已加载版本的完整快照（活动初始化时应固定它，见任务书 §8.5）。 */
    public WarZoneSnapshot snapshot() {
        return requireLoaded();
    }

    private WarZoneSnapshot requireLoaded() {
        WarZoneSnapshot current = snapshot;
        if (current == null) {
            throw new IllegalStateException("用途 " + purpose + " 的战区尚未加载：先调 load(atMs)，"
                    + "不要在这里自己算一份（各节点自行计算会得到不同结果）");
        }
        return current;
    }
}