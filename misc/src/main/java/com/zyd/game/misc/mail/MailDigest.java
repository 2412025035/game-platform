package com.zyd.game.misc.mail;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** 邮件意图的稳定 SHA-256 摘要；用于幂等重试时识别“同键不同内容”。 */
public final class MailDigest {

    private MailDigest() {
    }

    /** 普通邮件草稿的完整业务内容；不含数据库生成的 id 与状态。 */
    public static String of(MailDraft draft) {
        return sha256(String.join("\n",
                Long.toString(draft.userId()),
                draft.type().name(),
                draft.title(),
                draft.body(),
                MailAttachments.format(draft.attachments()) == null
                        ? "" : MailAttachments.format(draft.attachments()),
                draft.operator(),
                draft.reason(),
                Long.toString(draft.createdAtMs()),
                Long.toString(draft.expireAtMs())));
    }

    /** 不包含创建时刻的摘要：GM 重试会由服务端重新决定 createdAtMs。 */
    public static String withoutCreatedAt(long userId, MailType type, String title, String body,
                                          List<MailAttachment> attachments, String operator,
                                          String reason, long expireAtMs) {
        return sha256(String.join("\n", Long.toString(userId), type.name(), title, body == null ? "" : body,
                nullToEmpty(MailAttachments.format(attachments)), operator, reason,
                Long.toString(expireAtMs)));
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
