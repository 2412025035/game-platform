package com.zyd.game.misc.warzone;

import java.util.List;
import java.util.Optional;

/**
 * 战区<b>查询</b>契约：只读，<b>不启动引擎、不连库</b>。
 *
 * <p><b>为什么是接口而不是实现</b>：三个角色的数据来源不同（游戏服读本地缓存/快照、
 * 跨服读自己启动时拉到的快照、GM 读发布仓储）。把「怎么拿到快照」留在实现里，
 * 契约只表达「怎么问」—— 这样 GM 的查询测试样例可以完全不碰游戏服资源库（任务书 §8.2 的验收）。
 *
 * <p><b>时间必须显式传</b>：所有方法都要求 {@code atMs}。没有「无参的当前版本」——
 * 那会让调用点在两个不同的时刻得到不同答案，而排查时无法复现。
 *
 * <p><b>并发</b>：实现必须线程安全（查询会被业务线程与 GM 并发调用）；
 * 返回值是不可变快照，调用方可以长期持有。
 */
public interface WarZoneQuery {

    /**
     * 取 {@code atMs} 时刻生效的版本。
     *
     * @throws WarZoneNotPublishedException 该用途在该时刻没有可用版本
     */
    WarZoneSnapshot snapshotFor(String purpose, long atMs);

    /** 取该用途的最新版本（不管是否已生效）；从未发布过时返回空。 */
    Optional<WarZoneSnapshot> latestFor(String purpose);

    /**
     * 取<b>指定版本</b>（用于「按固定版本启动」：跨服进程、延迟启动的活动）。
     *
     * <p>缺了它，调用方只能「先取最新、再比较版本号」—— 而在两次调用之间若有新发布，
     * 就会拿到另一个版本却不自知（任务书 §8.5「不能因为启动晚了而选中新周期」）。
     *
     * @return 该版本；不存在返回空（调用方必须显式处理，不能退化成「用最新」）
     */
    Optional<WarZoneSnapshot> versionFor(String purpose, long snapshotVersion);

    /** 取区间内发布过的版本（按 snapshotVersion 升序、不可变）。 */
    List<WarZoneSnapshot> history(String purpose, long fromMs, long toMs);

    /**
     * 当前修订号（乐观锁的令牌；从未发布过返回 0）。
     *
     * <p><b>为什么它属于「查询」而不是「发布」</b>（2026-11-04 加）：GM 提人工发布时要带
     * {@code expectedRevision}，而它是<b>读</b>出来的。以前只有
     * {@link com.zyd.game.misc.warzone.publish.WarZoneRepository#currentRevision} 上有这个方法，
     * 于是跨进程的 GM 只能靠「先发一次、吃一次 conflict、从结果里抄回修订号」拿到它 ——
     * 每次打开页面都要多一次必然失败的写入请求，而那条 conflict 日志会让人以为有人并发改过。
     *
     * <p>语义与 {@code WarZoneRepository#currentRevision} 完全相同，实现可以复用一个方法同时满足两个接口。
     */
    long currentRevision(String purpose);

    /**
     * 反向索引：{@code atMs} 时刻某个服属于哪个战区。
     *
     * @throws WarZoneNotPublishedException 该用途在该时刻没有可用版本
     * @return 战区身份；该服被排除在任何战区之外时返回 {@code null}
     */
    WarZoneRef warZoneOf(String purpose, long atMs, int zoneId);
}