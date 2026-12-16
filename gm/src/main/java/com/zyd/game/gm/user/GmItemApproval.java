package com.zyd.game.gm.user;

/**
 * <b>一条审批证据</b>（{@code platform_gm.gm_item_approval} 的一行）。
 *
 * <p>只增不改：每次「进入待审批」「批准」「否决」「作废」都是一行。
 * 一条命令最多有一个最终决定（{@code finalCommandId} 上的唯一键保证）。
 *
 * @param approvalId     自增 id
 * @param commandId      被审批的命令
 * @param decision       决定
 * @param finalCommandId 最终决定行等于 {@code commandId}；待审批行为 {@code null}
 * @param approver       审批人；待审批行为 {@code null}
 * @param payloadDigest  写这一行时的意图摘要（冻结载荷，派发前必须与命令当前摘要一致）
 * @param ruleSnapshot   受理时命中的规则内容；事后可重建「当时为什么需要审批」
 * @param preview        审批时冻结的预览上下文（定义摘要等，派发时原样带回游戏服复核）；{@code null} = 未预览/免审批
 * @param reason         审批意见；可为 {@code null}
 * @param batchId        批次号：同一次批量审批写下的多行共用一个值，{@code null} = 单条审批
 * @param createdAtMs    写入时刻
 * @param decidedAtMs    最终决定时刻；待审批行为 {@code null}
 */
public record GmItemApproval(long approvalId, String commandId, Decision decision, String finalCommandId,
                             String approver, String payloadDigest, String ruleSnapshot, Preview preview,
                             String reason, String batchId, long createdAtMs, Long decidedAtMs) {

    /**
     * 兼容构造（C5 之前的调用，没有批次号）。
     */
    public GmItemApproval(long approvalId, String commandId, Decision decision, String finalCommandId,
                          String approver, String payloadDigest, String ruleSnapshot, Preview preview,
                          String reason, long createdAtMs, Long decidedAtMs) {
        this(approvalId, commandId, decision, finalCommandId, approver, payloadDigest, ruleSnapshot,
                preview, reason, null, createdAtMs, decidedAtMs);
    }

    /**
     * 兼容旧构造（没有预览上下文，也没有批次号）：审批行不携带定义版本，派发时不带确认上下文。
     */
    public GmItemApproval(long approvalId, String commandId, Decision decision, String finalCommandId,
                          String approver, String payloadDigest, String ruleSnapshot, String reason,
                          long createdAtMs, Long decidedAtMs) {
        this(approvalId, commandId, decision, finalCommandId, approver, payloadDigest, ruleSnapshot, null,
                reason, null, createdAtMs, decidedAtMs);
    }

    /**
     * 审批时冻结的预览上下文（来自 {@code user.item.preview} 的成功应答）。
     *
     * <p>四个字段都必须原样带回：游戏服复核的是「同一条投递路径、同一个缓存实例与修订、
     * 同一版定义」。少带任何一项，复核就会退化成「只看摘要」。
     *
     * @param deliveryPath     {@code INVENTORY} / {@code MAIL}
     * @param cacheInstanceId  预览时的缓存实例；邮件路径为空
     * @param cacheRevision    预览时的缓存修订；邮件路径为 0
     * @param definitionDigest 预览时的相关定义摘要
     */
    public record Preview(String deliveryPath, String cacheInstanceId, long cacheRevision,
                          String definitionDigest) {

        public Preview {
            if (deliveryPath == null || deliveryPath.isBlank()) {
                throw new IllegalArgumentException("preview.deliveryPath 不能为空");
            }
            if (cacheRevision < 0) {
                throw new IllegalArgumentException("preview.cacheRevision 不能为负：" + cacheRevision);
            }
            if (definitionDigest == null || definitionDigest.isBlank()) {
                throw new IllegalArgumentException("preview.definitionDigest 不能为空");
            }
        }
    }

    /** 审批决定。 */
    public enum Decision {
        /** 等待第二人审批：命令不得派发。 */
        PENDING,
        /** 已批准：命令可以派发，但摘要必须仍然一致。 */
        APPROVED,
        /** 已否决：命令终结，不派发。 */
        DENIED,
        /** 被新的意图取代：不派发。 */
        SUPERSEDED;

        /** 是否是最终决定（不再变化）。 */
        public boolean isFinal() {
            return this != PENDING;
        }
    }

    public GmItemApproval {
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空");
        }
        if (decision == null) {
            throw new IllegalArgumentException("decision 不能为空");
        }
        if (payloadDigest == null || !payloadDigest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("payloadDigest 必须是 64 位小写十六进制： " + payloadDigest);
        }
        if (decision == Decision.PENDING) {
            if (finalCommandId != null || approver != null || decidedAtMs != null) {
                throw new IllegalArgumentException("PENDING 行不能带最终决定字段");
            }
        } else {
            if (!commandId.equals(finalCommandId)) {
                throw new IllegalArgumentException("最终决定行的 finalCommandId 必须等于 commandId");
            }
            if (approver == null || approver.isBlank()) {
                throw new IllegalArgumentException("最终决定必须有审批人");
            }
            if (decidedAtMs == null) {
                throw new IllegalArgumentException("最终决定必须有 decidedAtMs");
            }
        }
        if (reason != null && reason.length() > GmItemCommand.MAX_RESULT_DETAIL_CHARS) {
            reason = reason.substring(0, GmItemCommand.MAX_RESULT_DETAIL_CHARS);
        }
        if (batchId != null && (batchId.isBlank() || batchId.length() > MAX_BATCH_ID_CHARS)) {
            throw new IllegalArgumentException("batchId 形态非法（1~" + MAX_BATCH_ID_CHARS + " 个字符）：" + batchId);
        }
    }

    /** 批次号的字符上限（与 DDL 的 {@code VARCHAR(64)} 对齐）。 */
    public static final int MAX_BATCH_ID_CHARS = 64;

    /** 这条证据是否允许命令派发：只有「已批准」允许。 */
    public boolean allowsDispatch() {
        return decision == Decision.APPROVED;
    }
}
