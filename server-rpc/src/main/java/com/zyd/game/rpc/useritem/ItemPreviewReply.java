package com.zyd.game.rpc.useritem;

import java.util.List;

/**
 * 所有者给出的真实发放预览。
 *
 * @param outcome       {@code OK} / {@code REJECTED} / {@code UNAVAILABLE}
 * @param resultCode    业务结论或不可用原因
 * @param message       给操作员看的说明
 * @param userId        目标用户
 * @param online        预览时是否在线
 * @param deliveryPath  INVENTORY / MAIL
 * @param readAtMs      读取时刻
 * @param cacheInstanceId 缓存实例；MAIL 为空
 * @param cacheRevision 缓存修订；MAIL 为 0，且不是持久化修订
 * @param definitionDigest 相关定义摘要
 * @param rows          逐项演算结果；MAIL 行只表示附件，granted 为 0
 * @param mailNotice    离线邮件“领取时再演算”的提示
 */
public record ItemPreviewReply(String outcome, String resultCode, String message, long userId,
                               boolean online, String deliveryPath, long readAtMs,
                               String cacheInstanceId, long cacheRevision, String definitionDigest,
                               List<Row> rows, String mailNotice) {

    public static final String OUTCOME_OK = "OK";
    public static final String OUTCOME_REJECTED = "REJECTED";
    public static final String OUTCOME_UNAVAILABLE = "UNAVAILABLE";

    public record Row(String type, int defineId, long requested, long currentAmount, long granted,
                      long overflow, String policy, long mailed, String convertedType,
                      int convertedDefineId, long convertedAmount, long convertedRemainder,
                      boolean rejected, String rejectReason) {
    }
}
