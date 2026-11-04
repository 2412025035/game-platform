package com.zyd.game.misc.consumer;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneDiff;
import com.zyd.game.misc.warzone.WarZoneQuery;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.publish.PublishMode;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.warzone.publish.WarZonePublicationService;

/**
 * GM 视角：<b>查当前/未来/历史，比较差异，提交人工指定结果</b>。
 *
 * <p><b>为什么这里全部返回 {@link Optional} 而不是抛 {@code WarZoneNotPublishedException}</b>：
 * 「还没发布」对 GM 是一个<b>要显示出来的状态</b>（页面上写「未发布」），
 * 而对游戏服是一个<b>必须拦住活动</b>的错误。同一件事在两个角色里的处置相反，
 * 所以 {@code WarZoneQuery.snapshotFor} 抛、这里转成空 —— 这个转换必须显式写在角色侧，
 * 不能靠调用方到处 try/catch。
 *
 * <p><b>为什么「提交人工结果」要返回差异与操作来源</b>：任务书 §8.4 要求发布记录
 * 「记录差异和操作来源」。差异在这里算（与预览用同一个 {@link WarZoneDiff}），
 * 操作来源由调用方传入 —— 本类不写存储，只把「该记什么」交出去。
 *
 * <p><b>并发</b>：无状态（只有两个不可变的协作者引用），可跨线程共享。
 */
public final class GmWarZoneConsole {

    private final String purpose;
    private final WarZoneQuery query;
    private final WarZonePublicationService service;

    public GmWarZoneConsole(String purpose, WarZoneQuery query, WarZonePublicationService service) {
        this.purpose = Objects.requireNonNull(purpose, "purpose");
        this.query = Objects.requireNonNull(query, "query");
        this.service = Objects.requireNonNull(service, "service");
    }

    /** 最新发布的版本（可能是未来才生效的）；从未发布时为空。 */
    public Optional<WarZoneSnapshot> latest() {
        return query.latestFor(purpose);
    }

    /**
     * {@code atMs} 时刻生效的版本。
     *
     * <p>用 {@code history(atMs, atMs + 1)} 定位，而不是「取最新再判断」——
     * 最新那份可能是未来版本，此时生效的是上一份；取最新再判断会显示「未发布」。
     */
    public Optional<WarZoneSnapshot> effectiveAt(long atMs) {
        List<WarZoneSnapshot> candidates = query.history(purpose, atMs, atMs + 1);
        return candidates.isEmpty() ? Optional.empty() : Optional.of(candidates.get(0));
    }

    /** 区间内发布过的版本（按版本升序）。 */
    public List<WarZoneSnapshot> history(long fromMs, long toMs) {
        return query.history(purpose, fromMs, toMs);
    }

    /** 两个版本之间的差异；任一版本不存在时为空。 */
    public Optional<WarZoneDiff> diff(long fromVersion, long toVersion) {
        Optional<WarZoneSnapshot> older = query.versionFor(purpose, fromVersion);
        Optional<WarZoneSnapshot> newer = query.versionFor(purpose, toVersion);
        if (older.isEmpty() || newer.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(WarZoneDiff.between(older.get(), newer.get()));
    }

    /**
     * 若发布 {@code plan}，相对当前最新版本的差异 —— GM 页面上的「预览差异」。
     *
     * <p>从来没有发布过时，整份划分都算「新增」（不是「无变化」）。
     */
    public WarZoneDiff previewDiff(PartitionPlan plan) {
        Objects.requireNonNull(plan, "plan");
        Optional<WarZoneSnapshot> current = query.latestFor(purpose);
        if (current.isEmpty()) {
            return new WarZoneDiff(plan.purpose(), plan.periodKey(), plan.assignedZoneIds(), List.of(),
                    List.of());
        }
        return WarZoneDiff.between(plan, current.get());
    }

    /**
     * 提交人工指定结果。
     *
     * <p>走的是与自动任务<b>同一个</b> {@link WarZonePublicationService}，所以校验、幂等、冲突检测
     * 一条都不会被绕过（任务书 §8.4「同一个发布入口及版本检查，不能绕过自动任务的校验」）。
     *
     * @param operator 操作来源（账号/工单号）；写进返回的 {@link ManualPublish}，由调用方持久化
     */
    public ManualPublish publishManual(String operator, PartitionPlan plan, long effectiveFromMs,
                                       long effectiveToMs, long expectedRevision) {
        Objects.requireNonNull(operator, "operator");
        if (operator.isBlank()) {
            throw new IllegalArgumentException("操作来源不能为空：发布记录要能回答「是谁改的」");
        }
        WarZoneDiff diff = previewDiff(plan);
        PublishResult result = service.publish(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision,
                operator, PublishMode.NORMAL);
        return new ManualPublish(operator, diff, result);
    }

    /**
     * 一次人工发布的结果材料：<b>操作来源 + 差异 + 发布结果</b>。
     *
     * @param operator 谁提交的
     * @param diff     相对发布前最新版本的差异（冲突时也照样给出，便于操作者看到「本来要改什么」）
     * @param result   发布结果（成功 / 冲突 / 幂等命中）
     */
    public record ManualPublish(String operator, WarZoneDiff diff, PublishResult result) {
    }
}