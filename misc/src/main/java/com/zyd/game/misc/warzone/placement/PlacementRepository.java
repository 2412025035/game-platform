package com.zyd.game.misc.warzone.placement;

/**
 * 承载方案的<b>写入契约</b>：只由控制面（发布角色）实现与调用。
 *
 * <p><b>为什么版本号由实现分配</b>：与 {@code WarZoneRepository} 同一条理由 ——
 * JVM 计数器重启归零，会让两份不同内容自称同一版本。
 *
 * <p><b>幂等与乐观锁的顺序不能反</b>：先判「内容相同 → 幂等命中」，
 * 再判 {@code expectedRevision}。写反了，「响应已提交但响应丢失」的重试会一直冲突。
 */
public interface PlacementRepository {

    /**
     * 追加一份承载方案。
     *
     * @param expectedRevision 调用方读到的修订号（乐观锁）
     * @param operator         操作来源；空串表示不知道，不编造
     * @param force            {@code true} = 显式强改（同期替换 / 交接受影响）
     * @return 发布结论（冲突走正常返回）
     */
    PlacementPublishResult append(String purpose, PlacementPlan plan, long expectedRevision, String operator,
                                  boolean force);

    /** 某个战区版本下的当前修订号；从未发布返回 0。 */
    long currentRevision(String purpose, long snapshotVersion);
}
