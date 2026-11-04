package com.zyd.game.rpc.warzone.consumer;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneDiff;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.rpc.warzone.WarZonePublishClient;
import com.zyd.game.rpc.warzone.WarZoneQueryClient;

/**
 * <b>GM 角色的组合根</b>：查当前 / 未来 / 历史、比较差异、提交人工指定结果。
 *
 * <p><b>为什么这里全部返回 {@link Optional} 而不是抛 {@code WarZoneNotPublishedException}</b>：
 * 「还没发布」对 GM 是一个<b>要显示出来的状态</b>（页面上写「未发布」），
 * 而对游戏服是一个<b>必须拦住活动</b>的错误。同一件事在两个角色里处置相反，
 * 所以 {@code WarZoneQueryClient} 用状态码表达、这里折成空 —— 这个转换必须显式写在角色侧，
 * 不能靠调用方到处 try/catch（那会写成 {@code catch (Exception e) { 当作没发布 }}，
 * 把网络故障也当成「没发布」）。
 *
 * <p><b>为什么人工发布要带 {@code expectedRevision}</b>：发布走的是与自动任务<b>同一个</b>入口，
 * 乐观锁不会被绕过。修订号必须先 {@link #currentRevision()} 读出来 —— 猜 0 会在已有发布时
 * 必然冲突，猜大了会静默覆盖掉别人的改动。
 *
 * <p><b>为什么 {@code force} 是一个显式参数而不是自动判断</b>：同期重发 / 在生效期内替换会把
 * 当前这一期切成两段（前半期旧分组、后半期新分组）。这件事只能由人决定，
 * 所以本类<b>不</b>替调用方推断「是不是强改」—— 它把 {@code force} 原样传下去，并把它记进日志。
 *
 * <p><b>失败与冲突都不抛</b>：{@link PublishResult#published()} 为 false 且带回当前修订号 ——
 * 调用方要重新读一遍再合并。做成异常会让 GM 客户端重试同一份过期请求，永远冲突。
 * 真正的传输故障（UNAVAILABLE / DEADLINE_EXCEEDED）仍然抛 {@code StatusRuntimeException}。
 *
 * <p><b>它不持有连接</b>：两个客户端由调用方创建/关闭。也<b>不写存储</b> ——
 * 「该记什么」（操作来源、差异）在这里算好交出去，落盘由发布服务负责（任务书 §8.4）。
 *
 * <p><b>并发</b>：无状态（只有不可变的协作者引用），可跨线程共享。
 */
public final class WarZoneGmRole {

    /** 每次人工发布都发（成功、冲突、幂等命中都发）：GM 操作审计的主要数据源。 */
    public static final String EVENT_PUBLISH = "warzone.gm.publish";

    private final String purpose;
    private final WarZoneQueryClient query;
    private final WarZonePublishClient publisher;
    private final LogSink logSink;

    public WarZoneGmRole(WarZoneQueryClient query, WarZonePublishClient publisher, String purpose,
                         LogSink logSink) {
        this.query = Objects.requireNonNull(query, "query");
        this.publisher = Objects.requireNonNull(publisher, "publisher");
        this.logSink = Objects.requireNonNull(logSink, "logSink");
        if (purpose == null || purpose.isBlank()) {
            throw new IllegalArgumentException("purpose 不能为空");
        }
        this.purpose = purpose;
    }

    /** 最新发布的版本（可能是未来才生效的）；从未发布时为空。 */
    public Optional<WarZoneSnapshot> latest() {
        WarZoneQueryClient.SnapshotReply reply = query.latest(purpose);
        return reply.ok() ? Optional.ofNullable(reply.snapshot()) : Optional.empty();
    }

    /**
     * {@code atMs} 时刻生效的版本。
     *
     * <p>用「按时刻查」而不是「取最新再判断」：最新那份可能是未来版本，此时生效的是上一份；
     * 取最新再判断会显示「未发布」，而实际上现在正在用上一期。
     */
    public Optional<WarZoneSnapshot> effectiveAt(long atMs) {
        WarZoneQueryClient.SnapshotReply reply = query.snapshotAt(purpose, atMs);
        return reply.ok() ? Optional.ofNullable(reply.snapshot()) : Optional.empty();
    }

    /** 区间内发布过的版本（按版本升序）。空列表 = 该区间没有发布记录（合法结果）。 */
    public List<WarZoneSnapshot> history(long fromMs, long toMs) {
        return query.history(purpose, fromMs, toMs);
    }

    /** 两个版本之间的差异；任一版本不存在时为空。 */
    public Optional<WarZoneDiff> diff(long fromVersion, long toVersion) {
        Optional<WarZoneSnapshot> older = version(fromVersion);
        Optional<WarZoneSnapshot> newer = version(toVersion);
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
        Optional<WarZoneSnapshot> current = latest();
        if (current.isEmpty()) {
            return new WarZoneDiff(plan.purpose(), plan.periodKey(), plan.assignedZoneIds(),
                    List.of(), List.of());
        }
        return WarZoneDiff.between(plan, current.get());
    }

    /** 当前修订号（乐观锁令牌；从未发布过返回 0）。 */
    public long currentRevision() {
        return query.currentRevision(purpose);
    }

    /**
     * 提交人工指定结果。
     *
     * @param operator         操作来源（账号 / 工单号）；空字符串在本地就被拒绝 ——
     *                         编一个来源比空着更糟，事后追责会指向一个不存在的人
     * @param effectiveFromMs  生效起点（可以在未来）
     * @param effectiveToMs    生效终点（不含）；-1 = 直到下一个版本
     * @param expectedRevision {@link #currentRevision()} 读到的值
     * @param force            {@code true} = 明确要强改（同期重发 / 生效期内替换）。
     *                         只在人明确确认后传 —— 服务端会拒绝没有声明的强改
     */
    public ManualPublish publishManual(String operator, PartitionPlan plan, long effectiveFromMs,
                                       long effectiveToMs, long expectedRevision, boolean force) {
        Objects.requireNonNull(plan, "plan");
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("操作来源不能为空：发布记录要能回答「是谁改的」");
        }
        WarZoneDiff diff = previewDiff(plan);
        PublishResult result = publisher.publish(plan, effectiveFromMs, effectiveToMs, expectedRevision,
                operator, force);
        logSink.log(result.published() ? LogLevel.INFO : LogLevel.WARN, EVENT_PUBLISH, Logs.fields(
                "purpose", purpose,
                "operator", operator,
                "periodKey", plan.periodKey(),
                "effectiveFromMs", effectiveFromMs,
                "effectiveToMs", effectiveToMs,
                "expectedRevision", expectedRevision,
                "force", force,
                "published", result.published(),
                "revision", result.revision(),
                "snapshotVersion", result.snapshotVersion(),
                "reason", result.reason()));
        return new ManualPublish(operator, diff, result);
    }

    private Optional<WarZoneSnapshot> version(long snapshotVersion) {
        WarZoneQueryClient.SnapshotReply reply = query.snapshotOfVersion(purpose, snapshotVersion);
        return reply.ok() ? Optional.ofNullable(reply.snapshot()) : Optional.empty();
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
