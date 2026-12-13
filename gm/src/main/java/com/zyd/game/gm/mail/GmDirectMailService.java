package com.zyd.game.gm.mail;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.zyd.game.gm.user.GmItemCommand;
import com.zyd.game.gm.user.GmItemScopePolicy;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.rpc.usermail.MailSendRequest;

/** 指定玩家直接 RPC 发信；不写 outbox，不做全批事务。 */
public final class GmDirectMailService {

    public static final int MAX_RECIPIENTS = 100;

    private final GmMailSendClient client;
    private final GmItemScopePolicy scopePolicy;
    private final LongSupplier clockMs;
    private final Supplier<String> requestKeys;

    public GmDirectMailService(GmMailSendClient client, GmItemScopePolicy scopePolicy) {
        this(client, scopePolicy, System::currentTimeMillis,
                () -> "gm-mail-" + UUID.randomUUID() + "-" + Instant.now().toEpochMilli());
    }

    GmDirectMailService(GmMailSendClient client, GmItemScopePolicy scopePolicy,
                        LongSupplier clockMs, Supplier<String> requestKeys) {
        this.client = Objects.requireNonNull(client);
        this.scopePolicy = Objects.requireNonNull(scopePolicy);
        this.clockMs = Objects.requireNonNull(clockMs);
        this.requestKeys = Objects.requireNonNull(requestKeys);
    }

    /** requestKey 为空时由服务端生成；生成后随响应返回，调用方重试必须复用。 */
    public GmDirectMailView send(String operator, GmDirectMailRequest request) {
        Objects.requireNonNull(request, "request");
        if (request.userIds() == null || request.userIds().isEmpty()) {
            throw new IllegalArgumentException("至少填写一个 userId");
        }
        Set<Long> unique = new LinkedHashSet<>();
        for (Long userId : request.userIds()) {
            if (userId == null || userId <= 0) {
                throw new IllegalArgumentException("userId 必须为正：" + userId);
            }
            unique.add(userId);
        }
        if (unique.size() > MAX_RECIPIENTS) {
            throw new IllegalArgumentException("单次最多 " + MAX_RECIPIENTS + " 个不同 userId");
        }
        String requestKey = request.requestKey();
        if (requestKey == null || requestKey.isBlank()) {
            requestKey = requestKeys.get();
        } else if (!requestKey.matches("[A-Za-z0-9:_.-]{1,96}")) {
            // "gm:" + key + ":" + userId 要能放进 SourceCommandId VARCHAR(128)。
            throw new IllegalArgumentException("requestKey 只允许 1~96 位字母数字及 :_.-");
        }
        MailType type = GmMailView.parseType(request.type());
        List<MailAttachment> attachments = toAttachments(request.attachments());
        if (request.expireAtMs() == null) {
            throw new IllegalArgumentException("expireAtMs 必填：RPC 超时后没有 outbox 可恢复首次过期时刻，"
                    + "重试必须原样带回它");
        }
        long now = clockMs.getAsLong();
        long expireAt = request.expireAtMs();
        if (expireAt <= now) {
            throw new IllegalArgumentException("expireAtMs 必须晚于当前时刻");
        }
        // 先用一个合法的占位 userId 复用标题/正文/附件/类型/过期校验；真实 userId 在下面逐个授权。
        new MailDraft(1L, type, request.title(), request.body(), attachments, operator,
                request.reason(), now, expireAt);
        List<GmItemCommand.Row> scopeRows = toScopeRows(attachments);
        // 先把整批权限判完，避免发到第三个才发现第四个越权。
        for (Long userId : unique) {
            scopePolicy.check(operator, userId, scopeRows);
        }

        List<GmDirectMailView.Recipient> results = new ArrayList<>(unique.size());
        for (Long userId : unique) {
            MailSendRequest rpc = new MailSendRequest(requestKey, userId, operator, request.reason(),
                    type.name(), request.title(), request.body(),
                    com.zyd.game.misc.mail.MailAttachments.format(attachments), expireAt);
            try {
                var reply = client.send(rpc);
                results.add(new GmDirectMailView.Recipient(userId, reply.reason(), reply.mailId(),
                        reply.message()));
            } catch (GmMailSendUnknownException e) {
                results.add(new GmDirectMailView.Recipient(userId, "UNKNOWN", 0L, e.getMessage()));
            }
        }
        return new GmDirectMailView(requestKey, expireAt, List.copyOf(results));
    }

    private static List<MailAttachment> toAttachments(List<GmMailView.Attachment> rows) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<MailAttachment> result = new ArrayList<>(rows.size());
        for (GmMailView.Attachment row : rows) {
            if (row == null) {
                throw new IllegalArgumentException("attachments 里有空项");
            }
            result.add(row.toDomain());
        }
        return List.copyOf(result);
    }

    private static List<GmItemCommand.Row> toScopeRows(List<MailAttachment> attachments) {
        return attachments.stream()
                .map(a -> new GmItemCommand.Row(a.type(), a.defineId(), a.amount()))
                .toList();
    }
}
