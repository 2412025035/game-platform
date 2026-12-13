package com.zyd.game.misc.mail;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** 邮件意图的稳定 SHA-256 摘要；每个字段带长度，避免正文里的分隔符造成拼接歧义。 */
public final class MailDigest {

    private MailDigest() {
    }

    public static String of(MailDraft draft) {
        return sha256(fields(Long.toString(draft.userId()), draft.type().name(), draft.title(),
                draft.body(), nullToEmpty(MailAttachments.format(draft.attachments())),
                draft.operator(), draft.reason(), Long.toString(draft.createdAtMs()),
                Long.toString(draft.expireAtMs())));
    }

    /** 不包含创建时刻：重试只比较业务意图与绝对过期时刻。 */
    public static String withoutCreatedAt(long userId, MailType type, String title, String body,
                                          List<MailAttachment> attachments, String operator,
                                          String reason, long expireAtMs) {
        return sha256(fields(Long.toString(userId), type.name(), title, body,
                nullToEmpty(MailAttachments.format(attachments)), operator, reason,
                Long.toString(expireAtMs)));
    }

    /** 广播摘要的范围部分；集合必须已排序去重。 */
    public static String broadcast(String mailDigest, String scopeType, Long scopeId,
                                   List<Integer> originZones, boolean includeFuture) {
        return sha256(fields(mailDigest, scopeType, scopeId == null ? "" : scopeId.toString(),
                originZones.toString(), Boolean.toString(includeFuture)));
    }

    private static String fields(String... values) {
        StringBuilder text = new StringBuilder();
        for (String value : values) {
            String normalized = nullToEmpty(value);
            text.append(normalized.length()).append(':').append(normalized).append(';');
        }
        return text.toString();
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("当前 JVM 不支持 SHA-256", e);
        }
    }
}
