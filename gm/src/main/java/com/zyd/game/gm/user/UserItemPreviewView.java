package com.zyd.game.gm.user;

import java.util.List;

/**
 * 发放预览的 GM 侧视图（{@code user.item.preview}）。
 *
 * <p>{@link #definitionDigest()} 与 {@link #cacheInstanceId()} / {@link #cacheRevision()}
 * 一起构成「审批时冻结的新鲜度上下文」：派发时原样带回游戏服，由它复核定义与库存是否变过。
 *
 * @param outcome          结论（{@code OK} / {@code REJECTED} / {@code UNAVAILABLE}）
 * @param resultCode       业务结论或不可用原因
 * @param message          给操作员看的说明
 * @param online           预览时是否在线（决定投递路径）
 * @param deliveryPath     {@code INVENTORY} / {@code MAIL}
 * @param cacheInstanceId  缓存实例；邮件路径为空
 * @param cacheRevision    缓存修订；邮件路径为 0（不是持久化修订）
 * @param definitionDigest 相关定义摘要（审批要冻结的就是它）
 * @param rows             逐项演算结果；离线邮件预览的行只表示附件（不伪造入包实发）
 * @param mailNotice       离线邮件“领取时再演算”的提示；在线预览为空串
 */
public record UserItemPreviewView(String outcome, String resultCode, String message, boolean online,
                                  String deliveryPath, String cacheInstanceId, long cacheRevision,
                                  String definitionDigest, List<Row> rows, String mailNotice) {

    /** 预览成功（定义摘要与新鲜度上下文可用）。 */
    public static final String OUTCOME_OK = "OK";

    /** 预览被业务拒绝（定义不存在、超上限…）：可以展示，但不该批准。 */
    public static final String OUTCOME_REJECTED = "REJECTED";

    /** 预览不可用（对端没配 / 没装配物品服务）：不是业务结论。 */
    public static final String OUTCOME_UNAVAILABLE = "UNAVAILABLE";

    public UserItemPreviewView {
        rows = rows == null ? List.of() : List.copyOf(rows);
        mailNotice = mailNotice == null ? "" : mailNotice;
    }

    /** 兼容旧调用（只关心审批上下文、不带逐项结果）。 */
    public UserItemPreviewView(String outcome, String resultCode, String message, boolean online,
                               String deliveryPath, String cacheInstanceId, long cacheRevision,
                               String definitionDigest) {
        this(outcome, resultCode, message, online, deliveryPath, cacheInstanceId, cacheRevision,
                definitionDigest, List.of(), "");
    }

    /** 能否拿它当审批冻结的上下文。 */
    public boolean usableForApproval() {
        return OUTCOME_OK.equals(outcome) && definitionDigest != null && !definitionDigest.isBlank();
    }

    /**
     * 一项预览结果。
     *
     * @param type              物品种类名
     * @param defineId          定义 id
     * @param requested         应发数量
     * @param currentAmount     预览时的当前持有量（离线邮件不伪造，固定为 0）
     * @param granted           预计进入持有量的数量（离线邮件固定为 0）
     * @param overflow          预计溢出数量
     * @param policy            防御/溢出策略
     * @param mailed            预计转邮件数量
     * @param convertedType     折算目标类型；无折算为空串
     * @param convertedDefineId 折算目标定义 id；无折算为 0
     * @param convertedAmount   折算目标数量；无折算为 0
     * @param convertedRemainder 折算余数
     * @param rejected          是否整笔拒收
     * @param rejectReason      拒收原因
     */
    public record Row(String type, int defineId, long requested, long currentAmount, long granted,
                      long overflow, String policy, long mailed, String convertedType,
                      int convertedDefineId, long convertedAmount, long convertedRemainder,
                      boolean rejected, String rejectReason) {
    }
}
