package com.zyd.game.gm.risk;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * GM 审核与处置的实现。
 *
 * <p><b>三条不变量</b>：
 * <ol>
 *   <li>每个改变都先落 {@code risk_action}（权威证据），再刷新运行期镜像；</li>
 *   <li>会改变玩家体验的动作（封禁/限制/拒绝登录/加白）必须有到期时间或明确说明，
 *       且不得超过配置上限 —— 「临时」不能变成永久；</li>
 *   <li>登录拒绝的镜像刷新失败时<b>抛给调用方</b>，不吞掉：库里已经生效，
 *       但登录服可能还没看到，页面必须能提示这件事。</li>
 * </ol>
 *
 * <p><b>并发</b>：各存储实现线程安全，本类无状态。
 */
public final class DefaultGmRiskService implements GmRiskService {

    /** 不改变玩家体验的动作：它们只有证据，没有运行期效果。 */
    private static final java.util.Set<RiskActionType> EVIDENCE_ONLY =
            java.util.EnumSet.of(RiskActionType.OBSERVE, RiskActionType.REVIEW,
                    RiskActionType.WHITELIST_ADD, RiskActionType.WHITELIST_REMOVE,
                    RiskActionType.UNBAN, RiskActionType.ALLOW_LOGIN);

    private final RiskReviewStore reviews;

    private final RiskActionStore actions;

    private final RiskWhitelistStore whitelists;

    private final RiskLoginDenyStore denies;

    private final RiskAppealStore appeals;

    private final RiskDenyMirror denyMirror;

    private final GmRiskProperties properties;

    private final java.util.function.LongSupplier clock;

    /** 批量处置的集合上限：一次请求不能变成长事务，也不能让页面卡死。 */
    public static final int MAX_BATCH = 100;

    public DefaultGmRiskService(RiskReviewStore reviews, RiskActionStore actions,
                                RiskWhitelistStore whitelists, RiskLoginDenyStore denies,
                                RiskAppealStore appeals, RiskDenyMirror denyMirror,
                                GmRiskProperties properties,
                                java.util.function.LongSupplier clock) {
        this.reviews = Objects.requireNonNull(reviews, "reviews");
        this.actions = Objects.requireNonNull(actions, "actions");
        this.whitelists = Objects.requireNonNull(whitelists, "whitelists");
        this.denies = Objects.requireNonNull(denies, "denies");
        this.appeals = Objects.requireNonNull(appeals, "appeals");
        this.denyMirror = denyMirror;
        this.properties = Objects.requireNonNull(properties, "properties");
        this.clock = clock == null ? System::currentTimeMillis : clock;
    }

    @Override
    public Stats stats(int windowHours) {
        int hours = windowHours <= 0 ? 24 : Math.min(windowHours, 720);
        long since = clock.getAsLong() - hours * 3_600_000L;
        long now = clock.getAsLong();
        // 生效中的拒绝 / 白名单：按列表统计（条目本来就少，且「现在是否生效」是行内字段）。
        long activeDenies = denies.list(500).stream().filter(d -> d.activeAt(now)).count();
        long activeWhitelist = whitelists.list(500).stream().filter(w -> w.activeAt(now)).count();
        RiskReviewStore.Counts reviewCounts = reviews.countsSince(since);
        RiskAppealStore.Counts appealCounts = appeals.countsSince(since);
        Metrics metrics = new Metrics(
                RiskMetrics.confirmRate(reviewCounts.byStatus()),
                RiskMetrics.falsePositiveRate(reviewCounts.byStatus()),
                RiskMetrics.appealAcceptRate(appealCounts.byStatus()));

        // 按组统计：拒绝数取处置流水（DENY_LOGIN / BAN），误伤申诉数取 ACCEPTED 申诉。
        java.util.Map<String, java.util.Map<String, Long>> actionByGroup =
                actions.countsByGroupAndActionSince(since);
        java.util.Map<String, Long> deniesByGroup = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, java.util.Map<String, Long>> e : actionByGroup.entrySet()) {
            long n = e.getValue().getOrDefault(RiskActionType.DENY_LOGIN.name(), 0L)
                    + e.getValue().getOrDefault(RiskActionType.BAN.name(), 0L);
            if (n > 0) {
                deniesByGroup.put(e.getKey(), n);
            }
        }
        java.util.Map<String, Long> appealsByGroup = new java.util.LinkedHashMap<>();
        java.util.Map<String, Long> falsePositivesByGroup = new java.util.LinkedHashMap<>();
        for (java.util.Map.Entry<String, java.util.Map<String, Long>> e
                : appealCounts.byGroup().entrySet()) {
            long total = 0L;
            for (long n : e.getValue().values()) {
                total += n;
            }
            if (total > 0) {
                appealsByGroup.put(e.getKey(), total);
            }
            long accepted = e.getValue().getOrDefault(RiskAppeal.Status.ACCEPTED.name(), 0L);
            if (accepted > 0) {
                falsePositivesByGroup.put(e.getKey(), accepted);
            }
        }
        GroupStats groups = new GroupStats(deniesByGroup, appealsByGroup, falsePositivesByGroup,
                reviews.breakdownSince(since).byGroup());
        return new Stats(hours, since, reviewCounts, actions.countsByActionSince(since),
                activeDenies, activeWhitelist, appealCounts, reviews.breakdownSince(since), metrics,
                groups);
    }

    @Override
    public Overview overview(int recentLimit) {
        return new Overview(reviews.countPending(), actions.recent(clampLimit(recentLimit)));
    }

    @Override
    public List<RiskReview> reviews(RiskReview.Status status, EntityType entityType, String entityId,
                                    int limit) {
        if (entityType != null && entityId != null && !entityId.isBlank()) {
            // 走索引前缀（EntityType, EntityId）：先规范化，避免大小写/空白差异查不到。
            entityId = entityType.normalizeId(entityId);
        }
        return reviews.query(status, entityType, entityId, clampLimit(limit));
    }

    @Override
    public RiskReview decideReview(String operator, long reviewId, RiskReview.Status status,
                                   String comment) {
        requireOperator(operator);
        if (status == null || status.pending()) {
            throw new IllegalArgumentException("处理结果必须是终态：" + status);
        }
        if (comment != null && comment.length() > 512) {
            throw new IllegalArgumentException("处理意见过长（最多 512）");
        }
        RiskReview review = reviews.find(reviewId).orElseThrow(() -> new GmRiskConflictException(
                "REVIEW_NOT_FOUND", "审核线索 " + reviewId + " 不存在"));
        long now = clock.getAsLong();
        if (!reviews.decide(reviewId, status, operator, comment, now)) {
            throw new GmRiskConflictException("REVIEW_ALREADY_DECIDED",
                    "审核线索 " + reviewId + " 已被别人处理（当前状态 "
                            + reviews.find(reviewId).map(r -> r.status().name()).orElse("?") + "）");
        }
        // 终态本身也进处置流水：知道「这条线索被关掉了」和线索引用的处置同样重要。
        RiskActionType actionType = status == RiskReview.Status.BANNED
                ? RiskActionType.BAN
                : status == RiskReview.Status.APPROVED ? RiskActionType.RESTRICT : RiskActionType.OBSERVE;
        appendAction(new RiskActionRecord.NewAction(review.entityType(), review.entityId(), actionType,
                "审核线索 #" + reviewId + " → " + status.name(), summarize(review), operator, null, now));
        return reviews.find(reviewId).orElseThrow(() -> new IllegalStateException(
                "审核线索 " + reviewId + " 处理后读不到"));
    }

    @Override
    public RiskActionRecord act(String operator, RiskActionType action, EntityType type, String entityId,
                                String reason, String evidence, Long expireHours) {
        return act(operator, action, type, entityId, reason, evidence, expireHours, RiskGroup.DEFAULT);
    }

    @Override
    public RiskActionRecord act(String operator, RiskActionType action, EntityType type, String entityId,
                                String reason, String evidence, Long expireHours, RiskGroup group) {
        requireOperator(operator);
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(type, "type");
        RiskGroup g = group == null ? RiskGroup.DEFAULT : group;
        long now = clock.getAsLong();
        Long expireAtMs = expireAt(expireHours, now, action, "md");
        RiskActionRecord record = appendAction(new RiskActionRecord.NewAction(type, entityId, action,
                reason, evidence, operator, expireAtMs, now, g));
        // 封禁/解封与拒绝登录共用同一套运行期开关：它们最终都是「这个实体能不能进来」。
        if (action == RiskActionType.BAN) {
            deny(g, type, entityId, reason, operator, expireAtMs == null ? defaultUntil(now) : expireAtMs, now);
        } else if (action == RiskActionType.UNBAN) {
            allow(type, entityId, reason, operator, now);
        }
        return record;
    }

    @Override
    public List<RiskActionRecord> history(EntityType type, String entityId, int limit) {
        Objects.requireNonNull(type, "type");
        return actions.findByEntity(type, entityId, clampLimit(limit));
    }

    @Override
    public RiskReview enqueueReview(String operator, EntityType type, String entityId, String level,
                                    String reason, String signals) {
        requireOperator(operator);
        Objects.requireNonNull(type, "type");
        String normalizedLevel = level == null ? "" : level.trim().toUpperCase(java.util.Locale.ROOT);
        if (!normalizedLevel.matches("L[0-6]")) {
            throw new IllegalArgumentException("档位必须是 L0..L6：" + level);
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("原因必填");
        }
        long now = clock.getAsLong();
        // 操作员进原因的前缀而不是 signals：线索被处理后，仍能看出是哪个操作员登记的。
        RiskReview review = reviews.insert(new RiskReview.NewReview(type, entityId, normalizedLevel,
                reason.trim(), signals, "manual", now));
        appendAction(new RiskActionRecord.NewAction(type, review.entityId(), RiskActionType.REVIEW,
                "手工登记线索 #" + review.reviewId() + "：" + reason.trim(),
                "level=" + normalizedLevel, operator, null, now));
        return review;
    }

    @Override
    public BatchResult actBatch(String operator, RiskActionType action, EntityType type,
                                List<String> entityIds, String reason, Long expireHours) {
        requireOperator(operator);
        Objects.requireNonNull(action, "action");
        Objects.requireNonNull(type, "type");
        if (entityIds == null || entityIds.isEmpty()) {
            throw new IllegalArgumentException("批量处置的实体集合不能为空");
        }
        if (entityIds.size() > MAX_BATCH) {
            throw new IllegalArgumentException("一次最多 " + MAX_BATCH + " 个实体，当前 " + entityIds.size());
        }
        // 先整体校验：id 规范化 + 参数（到期时间上限）都在写任何一行之前检查。
        List<String> normalized = new java.util.ArrayList<>(entityIds.size());
        for (String entityId : entityIds) {
            String id = type.normalizeId(entityId);
            if (!normalized.contains(id)) {
                normalized.add(id);
            }
        }
        long now = clock.getAsLong();
        expireAt(expireHours, now, action, "md");

        List<RiskActionRecord> applied = new java.util.ArrayList<>(normalized.size());
        List<String> failures = new java.util.ArrayList<>();
        for (String id : normalized) {
            try {
                applied.add(act(operator, action, type, id, reason, "batch=" + normalized.size(), expireHours));
            } catch (RuntimeException e) {
                // 逐条独立：已经成功的行不回滚（它们在库里与流水里都是事实），失败如实报告。
                failures.add(id + "：" + e.getClass().getSimpleName()
                        + (e.getMessage() == null ? "" : "（" + e.getMessage() + "）"));
            }
        }
        return new BatchResult(applied, failures);
    }

    @Override
    public RiskWhitelistEntry addWhitelist(String operator, EntityType type, String entityId, String reason,
                                           long expireHours) {
        requireOperator(operator);
        long now = clock.getAsLong();
        long expireAtMs = boundedExpire(expireHours, now, properties.maxWhitelistHours(), "白名单");
        RiskWhitelistEntry entry = whitelists.insert(type, entityId, properties.environment(), reason,
                operator, expireAtMs, now);
        appendAction(new RiskActionRecord.NewAction(type, entityId, RiskActionType.WHITELIST_ADD,
                reason, "whitelist=" + entry.whitelistId() + " env=" + properties.environment(),
                operator, expireAtMs, now));
        return entry;
    }

    @Override
    public RiskWhitelistEntry revokeWhitelist(String operator, long whitelistId, String reason) {
        requireOperator(operator);
        long now = clock.getAsLong();
        RiskWhitelistEntry entry = whitelists.find(whitelistId).orElseThrow(() -> new GmRiskConflictException(
                "WHITELIST_NOT_FOUND", "白名单 " + whitelistId + " 不存在"));
        if (!whitelists.revoke(whitelistId, now)) {
            throw new GmRiskConflictException("WHITELIST_ALREADY_REVOKED",
                    "白名单 " + whitelistId + " 已被撤销");
        }
        appendAction(new RiskActionRecord.NewAction(entry.targetType(), entry.targetValue(),
                RiskActionType.WHITELIST_REMOVE, reason == null || reason.isBlank() ? "撤销白名单" : reason,
                "whitelist=" + whitelistId, operator, null, now));
        return whitelists.find(whitelistId).orElseThrow(() -> new IllegalStateException(
                "白名单 " + whitelistId + " 撤销后读不到"));
    }

    @Override
    public List<RiskWhitelistEntry> whitelist(int limit) {
        return whitelists.list(clampLimit(limit));
    }

    @Override
    public RiskLoginDeny denyLogin(String operator, EntityType type, String entityId, String reason,
                                   long untilHours) {
        requireOperator(operator);
        long now = clock.getAsLong();
        long untilMs = boundedExpire(untilHours, now, properties.maxDenyHours(), "登录拒绝");
        RiskLoginDeny deny = deny(type, entityId, reason, operator, untilMs, now);
        appendAction(new RiskActionRecord.NewAction(type, entityId, RiskActionType.DENY_LOGIN, reason,
                "deny=" + deny.denyId() + " until=" + untilMs, operator, untilMs, now));
        return deny;
    }

    @Override
    public int allowLogin(String operator, EntityType type, String entityId, String reason) {
        requireOperator(operator);
        long now = clock.getAsLong();
        int revoked = allow(type, entityId, reason, operator, now);
        return revoked;
    }

    @Override
    public List<RiskLoginDeny> denies(int limit) {
        return denies.list(clampLimit(limit));
    }

    @Override
    public RiskAppeal fileAppeal(String operator, EntityType type, String entityId, Long userId,
                                 String content) {
        return fileAppeal(operator, type, entityId, userId, content, RiskGroup.DEFAULT);
    }

    @Override
    public RiskAppeal fileAppeal(String operator, EntityType type, String entityId, Long userId,
                                 String content, RiskGroup group) {
        requireOperator(operator);
        Objects.requireNonNull(type, "type");
        RiskGroup g = group == null ? RiskGroup.DEFAULT : group;
        long now = clock.getAsLong();
        // 申诉原文只进 risk_appeal；处置流水只记摘要（id + 对象 + 长度），不复制玩家内容。
        RiskAppeal appeal = appeals.insert(new RiskAppeal.NewAppeal(type, entityId, userId, content, now, g));
        appendAction(new RiskActionRecord.NewAction(type, appeal.entityId(), RiskActionType.REVIEW,
                "申诉登记 #" + appeal.appealId(), "appeal=" + appeal.appealId()
                        + " contentLength=" + appeal.content().length(), operator, null, now));
        return appeal;
    }

    @Override
    public List<RiskAppeal> appeals(RiskAppeal.Status status, EntityType entityType, String entityId,
                                    int limit) {
        if (entityType != null && entityId != null && !entityId.isBlank()) {
            entityId = entityType.normalizeId(entityId);
        }
        return appeals.query(status, entityType, entityId, clampLimit(limit));
    }

    @Override
    public RiskAppeal decideAppeal(String operator, long appealId, RiskAppeal.Status status,
                                   String handleResult) {
        requireOperator(operator);
        if (status == null || status.pending()) {
            throw new IllegalArgumentException("处理结果必须是终态：" + status);
        }
        if (handleResult == null || handleResult.isBlank()) {
            throw new IllegalArgumentException("处理结论必填");
        }
        if (handleResult.length() > 512) {
            throw new IllegalArgumentException("处理结论过长（最多 512）");
        }
        RiskAppeal appeal = appeals.find(appealId).orElseThrow(() -> new GmRiskConflictException(
                "APPEAL_NOT_FOUND", "申诉 " + appealId + " 不存在"));
        long now = clock.getAsLong();
        // 先条件更新抢下这条申诉，再解除拒绝：反过来会在并发「一拒一准」时
        // 悄悄把拒绝解掉（另一个 GM 的结果是驳回）。解除失败会抛出，提示手工处理。
        if (!appeals.decide(appealId, status, handleResult, operator, now)) {
            throw new GmRiskConflictException("APPEAL_ALREADY_DECIDED",
                    "申诉 " + appealId + " 已被别人处理（当前状态 "
                            + appeals.find(appealId).map(a -> a.status().name()).orElse("?") + "）");
        }
        if (status == RiskAppeal.Status.ACCEPTED) {
            // 申诉已记为通过，但拒绝没解掉（镜像失败等）时必须让调用方知道：
            // 库里还会拒登录，玩家依然进不来，需要重试或手工解除。
            try {
                allow(appeal.entityType(), appeal.entityId(), "申诉通过 #" + appealId, operator, now);
            } catch (RuntimeException e) {
                throw new GmRiskUnavailableException("APPEAL_ACCEPTED_DENY_NOT_CLEARED",
                        "申诉 #" + appealId + " 已记为通过，但解除登录拒绝失败（"
                                + e.getClass().getSimpleName()
                                + "）：请在「登录拒绝」里手工解除，或稍后重试");
            }
        }
        appendAction(new RiskActionRecord.NewAction(appeal.entityType(), appeal.entityId(),
                status == RiskAppeal.Status.ACCEPTED ? RiskActionType.ALLOW_LOGIN : RiskActionType.OBSERVE,
                "申诉 #" + appealId + " → " + status.name() + "：" + handleResult,
                "appeal=" + appealId, operator, null, now));
        return appeals.find(appealId).orElseThrow(() -> new IllegalStateException(
                "申诉 " + appealId + " 处理后读不到"));
    }

    /** 写库 + 刷新镜像（镜像失败上抛，库里已经生效）。 */
    private RiskLoginDeny deny(EntityType type, String entityId, String reason, String operator,
                               long untilMs, long now) {
        return deny(RiskGroup.DEFAULT, type, entityId, reason, operator, untilMs, now);
    }

    private RiskLoginDeny deny(RiskGroup group, EntityType type, String entityId, String reason,
                               String operator, long untilMs, long now) {
        String id = type.normalizeId(entityId);
        RiskLoginDeny deny = denies.insert(group, type, id, reason, operator, untilMs, now);
        refreshMirror(type, id, now);
        return deny;
    }

    /** 撤销生效中的拒绝并刷新镜像。 */
    private int allow(EntityType type, String entityId, String reason, String operator, long now) {
        String id = type.normalizeId(entityId);
        int revoked = denies.revokeActive(type, id, now);
        refreshMirror(type, id, now);
        if (revoked > 0) {
            appendAction(new RiskActionRecord.NewAction(type, id, RiskActionType.ALLOW_LOGIN,
                    reason == null || reason.isBlank() ? "解除登录拒绝" : reason,
                    "revoked=" + revoked, operator, null, now));
        }
        return revoked;
    }

    private void refreshMirror(EntityType type, String id, long now) {
        if (denyMirror == null) {
            throw new GmRiskUnavailableException("DENY_MIRROR_NOT_CONFIGURED",
                    "登录拒绝已写入管理库，但本部署未配置镜像 Redis（gm.risk.deny-mirror.host）："
                            + "登录服暂时看不到这条拒绝");
        }
        try {
            denyMirror.refresh(type, id, denies.findActive(type, id, now));
        } catch (RuntimeException e) {
            throw new GmRiskUnavailableException("DENY_MIRROR_FAILED",
                    "登录拒绝已写入管理库，但刷新镜像 Redis 失败：" + e.getClass().getSimpleName()
                            + "（登录服可能延迟生效，稍后重试或手工解除）");
        }
    }

    private RiskActionRecord appendAction(RiskActionRecord.NewAction action) {
        return actions.append(action);
    }

    /**
     * 到期时刻：证据类动作允许 {@code null}；其余必须有，且不超过上限。
     *
     * <p>这里用 {@code md}（毫秒小数位）占位只是为了让错误信息里带上单位，
     * 实际换算在 {@link #boundedExpire}。
     */
    private Long expireAt(Long expireHours, long now, RiskActionType action, String ignored) {
        if (expireHours == null) {
            if (!EVIDENCE_ONLY.contains(action)) {
                throw new IllegalArgumentException("动作 " + action + " 会改变玩家体验，必须给到期小时数");
            }
            return null;
        }
        return boundedExpire(expireHours, now, properties.maxDenyHours(), "处置");
    }

    /** 封禁没有给到期时间时的默认值：上限。 */
    private long defaultUntil(long now) {
        return now + properties.maxDenyHours() * 3_600_000L;
    }

    /** 校验小时数并换算成毫秒时刻（1..max 小时）。 */
    private static long boundedExpire(long hours, long now, long maxHours, String what) {
        if (hours <= 0) {
            throw new IllegalArgumentException(what + "的小时数必须为正：" + hours);
        }
        if (hours > maxHours) {
            throw new IllegalArgumentException(what + "最长 " + maxHours + " 小时，请求 " + hours + " 小时");
        }
        return now + hours * 3_600_000L;
    }

    /** 线索摘要：只放档位、原因与信号，不复制实体 id 之外的任何内容（id 本来就要显示）。 */
    private static String summarize(RiskReview review) {
        StringBuilder text = new StringBuilder("entity=").append(review.entityType().code())
                .append(':').append(review.entityId()).append(" level=").append(review.level())
                .append(" reason=").append(review.reason());
        Optional.ofNullable(review.signals()).filter(s -> !s.isBlank())
                .ifPresent(s -> text.append(" signals=").append(s));
        return text.length() > 2048 ? text.substring(0, 2048) : text.toString();
    }

    private static int clampLimit(int limit) {
        if (limit <= 0) {
            return 50;
        }
        return Math.min(limit, 500);
    }

    private static void requireOperator(String operator) {
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("操作员不能为空（身份来自会话，不接受请求体）");
        }
    }
}
