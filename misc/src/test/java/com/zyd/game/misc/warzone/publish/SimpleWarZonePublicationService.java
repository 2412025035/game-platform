package com.zyd.game.misc.warzone.publish;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;

/**
 * 用例用的发布服务实现：预览直接走计算器，发布直接走仓储。
 *
 * <p><b>它证明了什么</b>：契约里的两个方法不需要任何额外状态 —— 自动路径与人工路径
 * 的差别只在「谁决定 {@code effectiveFromMs}」，不在代码路径。任何实现若把两条路
 * 分成两套校验，这个类就是反例。
 */
public final class SimpleWarZonePublicationService implements WarZonePublicationService {

    /** 用例里没有「操作人」概念，统一记成这个值（发布记录的真实来源由真实库用例覆盖）。 */
    public static final String TEST_OPERATOR = "test";

    private final WarZoneRepository repository;

    /**
     * 用例便利重载：等价于以 {@link #TEST_OPERATOR} 发布。
     *
     * <p>契约本身要求 {@code operator} 必填（发布记录要能回答「是谁改的」）；
     * 这里只是让几十处用例不必每处都写一个没有意义的字符串。
     */
    public PublishResult publish(String purpose, PartitionPlan plan, long effectiveFromMs, long effectiveToMs,
                                 long expectedRevision) {
        return publish(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision, TEST_OPERATOR,
                PublishMode.NORMAL);
    }

    public PublishResult publish(String purpose, PartitionPlan plan, long effectiveFromMs, long effectiveToMs,
                                 long expectedRevision, String operator) {
        return publish(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision, operator,
                PublishMode.NORMAL);
    }

    public SimpleWarZonePublicationService(WarZoneRepository repository) {
        this.repository = repository;
    }

    @Override
    public PartitionPlan preview(WarZoneRule rule, ZoneDirectorySnapshot directory, long basisMs) {
        return WarZonePartitionCalculator.plan(rule, directory, basisMs);
    }

    @Override
    public PublishResult publish(String purpose, PartitionPlan plan, long effectiveFromMs, long effectiveToMs,
                                 long expectedRevision, String operator, PublishMode mode) {
        if (!plan.purpose().equals(purpose)) {
            throw new IllegalArgumentException("用途不一致：plan.purpose=" + plan.purpose() + "，purpose=" + purpose);
        }

        return repository.append(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision, operator, mode);
    }
}