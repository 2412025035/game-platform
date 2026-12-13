package com.zyd.game.gm.mail;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import com.zyd.game.gm.user.GmItemCommand;
import com.zyd.game.gm.user.GmItemScopePolicy;
import com.zyd.game.misc.id.IdGenerator;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDigest;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.misc.mail.broadcast.MailBroadcast;
import com.zyd.game.misc.mail.broadcast.MailBroadcastDraft;
import com.zyd.game.misc.mail.broadcast.MailBroadcastScope;
import com.zyd.game.misc.mail.broadcast.MailBroadcastStore;

/** 广播创建、幂等、范围授权与停止领取。 */
public final class GmBroadcastMailService {

    private final MailBroadcastStore store;
    private final GmMailZoneDirectory zones;
    private final GmItemScopePolicy scopePolicy;
    private final IdGenerator ids;
    private final java.util.function.LongSupplier clockMs;

    public GmBroadcastMailService(MailBroadcastStore store, GmMailZoneDirectory zones,
                                  GmItemScopePolicy scopePolicy, IdGenerator ids,
                                  java.util.function.LongSupplier clockMs) {
        this.store = Objects.requireNonNull(store);
        this.zones = Objects.requireNonNull(zones);
        this.scopePolicy = Objects.requireNonNull(scopePolicy);
        this.ids = Objects.requireNonNull(ids);
        this.clockMs = Objects.requireNonNull(clockMs);
    }

    public GmBroadcastMailView create(String operator, GmBroadcastMailRequest request) {
        Objects.requireNonNull(request);
        String key = requireKey(request.requestKey());
        MailBroadcastScope scope = parseScope(request.scopeType());
        Long scopeId = request.scopeId();
        MailType type = GmMailView.parseType(request.type());
        List<MailAttachment> attachments = attachments(request.attachments());
        long now = clockMs.getAsLong();
        var existing = store.findByIdempotencyKey(operator, key);
        // 幂等重试先回读冻结范围：即使资源库后来不可用，也不能挡住原请求的重试。
        List<Integer> originZones = existing.map(MailBroadcast::originZoneIds)
                .orElseGet(() -> resolveZones(scope, scopeId).stream()
                        .distinct().sorted().toList());
        // 重试可以省略 expireAtMs：沿用首次的绝对时刻；即使邮件已过期，也应返回原模板而不是拒绝重试。
        long expire = request.expireAtMs() != null ? request.expireAtMs()
                : existing.map(MailBroadcast::expireAtMs).orElse(now + type.defaultExpiryMs());
        String mailDigest = MailDigest.withoutCreatedAt(0L, type, request.title(), request.body(),
                attachments, operator, request.reason(), expire);
        String digest = MailDigest.broadcast(mailDigest, scope.name(), scopeId, originZones,
                request.includeFuture());

        if (existing.isPresent()) {
            if (!existing.get().payloadDigest().equals(digest)) {
                throw new GmMailRejectedException("IDEMPOTENCY_CONFLICT",
                        "同一 requestKey 已用于另一封广播：" + key);
            }
            return GmBroadcastMailView.of(existing.get());
        }
        if (expire <= now) {
            throw new IllegalArgumentException("expireAtMs 必须晚于当前时刻");
        }
        // 新模板才做完整草稿校验；旧模板的过期重试走上面的幂等返回。
        new com.zyd.game.misc.mail.MailDraft(1L, type, request.title(), request.body(), attachments,
                operator, request.reason(), now, expire);
        checkScope(operator, scope, originZones, attachments);
        long id = ids.next();
        MailBroadcastDraft draft = new MailBroadcastDraft(key, digest, scope, scopeId, originZones,
                request.includeFuture(), type, request.title(), request.body(), attachments,
                request.reason(), now, expire);
        try {
            store.insert(id, operator, draft);
        } catch (RuntimeException duplicate) {
            // 两个相同 requestKey 并发提交：唯一键只允许一个事务成功。回读并核对内容。
            var raced = store.findByIdempotencyKey(operator, key);
            if (raced.isPresent() && raced.get().payloadDigest().equals(digest)) {
                return GmBroadcastMailView.of(raced.get());
            }
            throw duplicate;
        }
        return store.find(id).map(GmBroadcastMailView::of)
                .orElseThrow(() -> new IllegalStateException("广播插入后查不到：" + id));
    }

    public GmBroadcastMailView terminate(long broadcastId) {
        MailBroadcast existing = store.find(broadcastId).orElseThrow(
                () -> new IllegalArgumentException("没有这封广播：" + broadcastId));
        if (!existing.terminated()) {
            store.terminate(broadcastId, clockMs.getAsLong());
        }
        return store.find(broadcastId).map(GmBroadcastMailView::of).orElseThrow();
    }

    public List<GmMailZoneDirectory.ZoneOption> zones() {
        return zones.listZones();
    }

    public List<GmMailZoneDirectory.UnitOption> units() {
        return zones.listUnits();
    }

    private List<Integer> resolveZones(MailBroadcastScope scope, Long scopeId) {
        return switch (scope) {
            case ALL -> List.of();
            case ZONE -> {
                if (scopeId == null || scopeId <= 0 || scopeId > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("ZONE 必须给正的原始区号");
                }
                yield List.of(scopeId.intValue());
            }
            case UNIT -> {
                if (scopeId == null || scopeId <= 0 || scopeId > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("UNIT 必须给正的合服单元 id");
                }
                List<Integer> resolved = zones.zonesOfUnit(scopeId.intValue());
                if (resolved == null || resolved.isEmpty()) {
                    throw new IllegalArgumentException("合服单元 " + scopeId
                            + " 没有任何原始区，拒绝创建广播（空范围不能退化成全服）");
                }
                yield resolved;
            }
        };
    }

    private void checkScope(String operator, MailBroadcastScope scope, List<Integer> originZones,
                            List<MailAttachment> attachments) {
        var itemRows = attachments.stream()
                .map(a -> new GmItemCommand.Row(a.type(), a.defineId(), a.amount())).toList();
        if (scope == MailBroadcastScope.ALL) {
            // 用一个合法但必然不属于有限白名单的 userId 无法表达“所有区”；直接检查配置更明确。
            var configured = scopePolicy.zoneIds(operator);
            if (!configured.isEmpty()) {
                throw new com.zyd.game.gm.user.GmItemScopeException("ITEM_SCOPE_DENIED",
                        "配置了 zoneIds 限制的操作员不能创建全服广播");
            }
            // 区服检查已在上面完成；这里用一个合法 userId 复用物品类型/defineId 白名单。
            scopePolicy.check(operator, com.zyd.game.misc.zone.ZoneUserIdCodec.encode(1, 1), itemRows);
            return;
        }
        for (Integer zone : originZones) {
            scopePolicy.check(operator, com.zyd.game.misc.zone.ZoneUserIdCodec.encode(zone, 1), itemRows);
        }
    }

    private static String requireKey(String key) {
        if (key == null || !key.matches("[A-Za-z0-9:_.-]{1,128}")) {
            throw new IllegalArgumentException("requestKey 需要 1~128 位字母数字及 :_.-");
        }
        return key;
    }

    private static MailBroadcastScope parseScope(String value) {
        try {
            return MailBroadcastScope.valueOf(value == null ? "" : value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("scopeType 必须是 ALL / ZONE / UNIT");
        }
    }

    private static List<MailAttachment> attachments(List<GmMailView.Attachment> rows) {
        if (rows == null) {
            return List.of();
        }
        List<MailAttachment> result = new ArrayList<>();
        for (GmMailView.Attachment row : rows) {
            result.add(row.toDomain());
        }
        return List.copyOf(result);
    }
}
