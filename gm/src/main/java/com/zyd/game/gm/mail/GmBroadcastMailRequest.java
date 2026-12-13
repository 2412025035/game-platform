package com.zyd.game.gm.mail;

import java.util.List;

/**
 * 全服/区服广播创建请求。
 *
 * @param requestKey     操作员内幂等键；重试不变
 * @param scopeType      ALL / ZONE / UNIT
 * @param scopeId        ZONE=原始区号，UNIT=合服单元；ALL 为 null
 * @param includeFuture  是否对创建后新注册角色可见
 */
public record GmBroadcastMailRequest(String requestKey, String scopeType, Long scopeId,
                                     boolean includeFuture, String type, String title, String body,
                                     List<GmMailView.Attachment> attachments, String reason,
                                     Long expireAtMs) {
}
