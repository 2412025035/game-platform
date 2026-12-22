package com.zyd.game.gm.risk;

import java.util.List;

/**
 * 风控审核台的服务层（审核决策、处置、白名单、登录拒绝）。
 *
 * <p><b>为什么写操作都返回流水</b>：GM 的每个改变都必须在 {@code risk_action} 留一行，
 * 返回值带它，页面与审计对账都能直接用，不需要再查一次。
 *
 * <p><b>操作员来自会话</b>：方法参数里的 {@code operator} 必须由控制层从认证信息取，
 * 不接受请求体里的身份。
 */
public interface GmRiskService {

    /** 概览：待审条数 + 最近的处置。 */
    Overview overview(int recentLimit);

    /**
     * 看板统计（全部来自权威表，不做估算）。
     *
     * @param windowHours 统计窗口（默认 24 小时，最多 720）
     */
    Stats stats(int windowHours);

    /** 按灰度/规则分组的看板汇总（拒绝数、误伤申诉数、线索数）。 */
    record GroupStats(java.util.Map<String, Long> deniesByGroup,
                      java.util.Map<String, Long> appealsByGroup,
                      java.util.Map<String, Long> falsePositivesByGroup,
                      java.util.Map<String, Long> reviewsByGroup) {

        static final GroupStats EMPTY = new GroupStats(java.util.Map.of(), java.util.Map.of(),
                java.util.Map.of(), java.util.Map.of());
    }

    /** 审核队列（按状态 / 实体过滤；最新的在前）。 */
    List<RiskReview> reviews(RiskReview.Status status, EntityType entityType, String entityId, int limit);

    /**
     * 手工登记一条线索（{@code source=manual}）。
     *
     * <p>决策面还没落地时，GM / 客服从工单、截图、玩家举报里得到的线索也要能进同一个队列，
     * 否则「审核」只能靠外部脚本直接写库（没有操作员、没有审计）。
     *
     * @param level 档位（{@code L0..L6}）
     */
    RiskReview enqueueReview(String operator, EntityType type, String entityId, String level,
                             String reason, String signals);

    /**
     * 处理一条审核线索。
     *
     * @param operator 操作员（会话）
     * @param reviewId 线索 id
     * @param status   终态（APPROVED / BANNED / DISMISSED）
     * @param comment  处理意见
     * @return 处理后的线索
     * @throws GmRiskConflictException 已被别人处理
     */
    RiskReview decideReview(String operator, long reviewId, RiskReview.Status status, String comment);

    /**
     * 对一个实体执行处置。
     *
     * @param action      动作
     * @param type        实体类型
     * @param entityId    实体 id
     * @param reason      原因（必填）
     * @param evidence    依据（可空）
     * @param expireHours 到期小时数；{@code null} = 不自动到期（仅限不改变玩家体验的动作）
     * @return 处置流水
     */
    RiskActionRecord act(String operator, RiskActionType action, EntityType type, String entityId,
                         String reason, String evidence, Long expireHours);

    /** 同一个实体执行处置并指定灰度/规则分组。 */
    default RiskActionRecord act(String operator, RiskActionType action, EntityType type, String entityId,
                                 String reason, String evidence, Long expireHours, RiskGroup group) {
        return act(operator, action, type, entityId, reason, evidence, expireHours);
    }

    /** 一个实体的处置历史。 */
    List<RiskActionRecord> history(EntityType type, String entityId, int limit);

    /**
     * 批量处置：对同一集合里的每个实体执行同一动作。
     *
     * <p><b>先整体校验、再逐条执行</b>：集合为空、超过上限、任一实体 id 非法或参数非法时
     * 一条都不执行。执行阶段逐条独立：某一条失败（例如镜像刷新失败）不阻止后面的，
     * 但失败会回到结果里，不会静默丢掉。
     *
     * @param action      动作
     * @param type        实体类型（整批同一类型：账号批量封禁、设备批量封禁……）
     * @param entityIds   实体 id 集合
     * @param reason      原因
     * @param expireHours 到期小时数（规则同单条）
     * @return 已执行与失败的明细
     */
    BatchResult actBatch(String operator, RiskActionType action, EntityType type, List<String> entityIds,
                         String reason, Long expireHours);

    /** 批量处置的结果：成功的流水 + 每个失败的「实体 id：原因」。 */
    record BatchResult(List<RiskActionRecord> applied, List<String> failures) {
    }

    /**
     * 加白名单。
     *
     * @param expireHours 有效期小时数（必填，且不超过上限）
     */
    RiskWhitelistEntry addWhitelist(String operator, EntityType type, String entityId, String reason,
                                    long expireHours);

    /** 撤销白名单（按 id）。 */
    RiskWhitelistEntry revokeWhitelist(String operator, long whitelistId, String reason);

    /** 列白名单（含过期/已撤销）。 */
    List<RiskWhitelistEntry> whitelist(int limit);

    /**
     * 拒绝登录 / 连接。
     *
     * @param untilHours 拒绝小时数（必填，且不超过上限）
     */
    RiskLoginDeny denyLogin(String operator, EntityType type, String entityId, String reason,
                            long untilHours);

    /** 解除该实体全部生效中的登录拒绝。 */
    int allowLogin(String operator, EntityType type, String entityId, String reason);

    /** 列登录拒绝（含过期/已解除）。 */
    List<RiskLoginDeny> denies(int limit);

    /**
     * 登记一条申诉（客服入口 / GM 代录）。
     *
     * @param userId  提交申诉的玩家；代录时可空
     * @param content 玩家原文
     */
    RiskAppeal fileAppeal(String operator, EntityType type, String entityId, Long userId,
                          String content);

    /** 登记申诉并指定灰度/规则分组（误伤申诉按组统计的来源）。 */
    default RiskAppeal fileAppeal(String operator, EntityType type, String entityId, Long userId,
                                  String content, RiskGroup group) {
        return fileAppeal(operator, type, entityId, userId, content);
    }

    /** 申诉队列（按状态 / 实体过滤；最新的在前）。 */
    List<RiskAppeal> appeals(RiskAppeal.Status status, EntityType entityType, String entityId,
                            int limit);

    /**
     * 处理一条申诉。
     *
     * <p>接受（{@code ACCEPTED}）时先解除该实体生效中的登录拒绝并刷新镜像，再写终态：
     * 镜像失败时整个处理失败（申诉仍待处理），不会出现「说解了却依然进不来」。
     * 拒绝（{@code REJECTED}）只留证据，不改动任何处置。
     *
     * @param handleResult 处理结论（必填）
     * @return 处理后的申诉
     * @throws GmRiskConflictException 已被别人处理 / 不存在
     */
    RiskAppeal decideAppeal(String operator, long appealId, RiskAppeal.Status status,
                            String handleResult);

    /**
     * 概览。
     *
     * @param pendingReviews 待审条数
     * @param recentActions  最近的处置
     */
    record Overview(long pendingReviews, List<RiskActionRecord> recentActions) {
    }

    /**
     * 看板统计。
     *
     * @param windowHours   窗口小时数（实际使用的值）
     * @param sinceMs       窗口起点
     * @param reviews       审核队列计数
     * @param actionsByType 处置按动作计数
     * @param activeDenies  当前生效中的登录拒绝条数（不受窗口影响）
     * @param activeWhitelist 当前生效中的白名单条数
     * @param appeals       申诉计数（窗口内的提交 / 处理，以及当前待处理）
     * @param breakdown     线索分布（按档位 / 来源）
     * @param metrics       换算后的比率（确认率 / 误报率 / 申诉通过率）
     */
    record Stats(int windowHours, long sinceMs, RiskReviewStore.Counts reviews,
                 java.util.Map<String, Long> actionsByType, long activeDenies, long activeWhitelist,
                 RiskAppealStore.Counts appeals, RiskReviewStore.Breakdown breakdown,
                 Metrics metrics, GroupStats groups) {

        public Stats(int windowHours, long sinceMs, RiskReviewStore.Counts reviews,
                     java.util.Map<String, Long> actionsByType, long activeDenies, long activeWhitelist,
                     RiskAppealStore.Counts appeals, RiskReviewStore.Breakdown breakdown,
                     Metrics metrics) {
            this(windowHours, sinceMs, reviews, actionsByType, activeDenies, activeWhitelist,
                    appeals, breakdown, metrics, GroupStats.EMPTY);
        }
    }

    /**
     * 看板比率（{@code 0..1}，分母为 0 时为 0）。
     *
     * @param confirmRate        线索确认率 =（BANNED + APPROVED）/ 已处理线索
     * @param falsePositiveRate  误报率 = DISMISSED / 已处理线索
     * @param appealAcceptRate   申诉通过率 = ACCEPTED / 已处理申诉
     */
    record Metrics(double confirmRate, double falsePositiveRate, double appealAcceptRate) {
    }
}
