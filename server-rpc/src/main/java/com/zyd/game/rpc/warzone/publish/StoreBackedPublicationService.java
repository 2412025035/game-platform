package com.zyd.game.rpc.warzone.publish;

import java.util.Objects;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.publish.PublishMode;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.warzone.publish.WarZonePublicationService;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.rpc.warzone.store.JdbcWarZoneStore;

/**
 * <b>仓储支撑的发布服务</b>：预览走 {@link WarZonePartitionCalculator}、发布走 {@link JdbcWarZoneStore}。
 *
 * <p><b>定位</b>：内部实现。抽出来的唯一原因是<b>两条入口必须共用同一份</b> ——
 * 常驻调度（{@link WarZonePublishRole}）与人工发布（{@link WarZonePublishProcess#run} 的
 * {@code --manual-publish} 模式）。各写一份的代价不是代码量，而是「人工路径少了乐观锁 / 少了摘要校验 /
 * 强改判定不同」这类漂移，而它们都不会当场报错，只会让两条路径写出的版本语义不一致。
 *
 * <p><b>并发</b>：无状态（只持有 {@code store}），可跨线程共享；唯一性由存储的乐观锁保证。
 */
final class StoreBackedPublicationService implements WarZonePublicationService {

    private final JdbcWarZoneStore store;

    StoreBackedPublicationService(JdbcWarZoneStore store) {
        this.store = Objects.requireNonNull(store, "store");
    }

    @Override
    public PartitionPlan preview(WarZoneRule rule, ZoneDirectorySnapshot directory, long basisMs) {
        return WarZonePartitionCalculator.plan(rule, directory, basisMs);
    }

    @Override
    public PublishResult publish(String purpose, PartitionPlan plan, long effectiveFromMs, long effectiveToMs,
                                 long expectedRevision, String operator, PublishMode mode) {
        return store.append(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision, operator, mode);
    }
}
