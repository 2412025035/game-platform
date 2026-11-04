package com.zyd.game.misc.warzone.publish;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;

/**
 * 战区发布服务：<b>自动周期任务与人工指定共用同一个入口</b>。
 *
 * <p><b>为什么共用</b>：两条路各写一份，校验就会漂移 —— 定时任务走了全套校验、
 * 人工指定漏掉「拆合服单元」，而两边都自称「已发布」。共用入口之后，
 * 「人工提前指定」只是 {@code effectiveFromMs} 在未来的同一种发布。
 *
 * <p><b>preview 无副作用</b>：纯计算，任何有目录快照的进程都能调（GM 预览差异就靠它）。
 *
 * <p><b>并发</b>：实现必须线程安全；{@code publish} 的冲突检测由仓储的乐观锁完成，
 * 不是由本接口的实现加锁完成（加锁只对单进程有效，见 {@link WarZoneRepository}）。
 */
public interface WarZonePublicationService {

    /**
     * 预览：算一次划分，<b>不写入任何东西</b>。
     *
     * @throws com.zyd.game.misc.warzone.WarZoneRuleException 校验失败（带全部失败项）
     */
    PartitionPlan preview(WarZoneRule rule, ZoneDirectorySnapshot directory, long basisMs);

    /**
     * 发布：把预览结果变成不可变快照。
     *
     * <p>校验已经在 {@link #preview} 里做过；本方法<b>不重复校验也不放宽</b> ——
     * 拿一个没经过预览的 {@link PartitionPlan} 来发布是调用方的错误（该类型只能由
     * {@code WarZonePartitionCalculator} 产出，构造器不对外保证合法）。
     *
     * @param purpose          用途（必须与 plan 的一致，防止「拿 A 用途的结果发到 B」）
     * @param plan             预览结果
     * @param effectiveFromMs  生效起点（可以在未来）
     * @param effectiveToMs    生效终点（不含）；{@code -1} = 直到下一个版本
     * @param expectedRevision 调用方读到的当前修订号（乐观锁）
     * @param operator         操作来源（账号 / 工单号；自动周期发布用
     *                         {@code PeriodicPublisher.SYSTEM_OPERATOR}）。
     *                         发布记录要能回答「是谁改的」，所以必填 —— 空字符串表示「不知道」，
     *                         实现原样存空，<b>不要</b>编一个默认来源
     * @param mode             发布意图：{@code NORMAL} 只允许正常换期；{@code FORCE} 才允许同期重发 /
     *                         在生效期内替换（见 {@link PublishMode}）。自动周期发布永远用 {@code NORMAL}
     * @return 结果（成功 / 冲突 / 幂等命中）；冲突时<b>不覆盖</b>
     */
    PublishResult publish(String purpose, PartitionPlan plan, long effectiveFromMs, long effectiveToMs,
                          long expectedRevision, String operator, PublishMode mode);
}