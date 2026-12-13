package com.zyd.game.gameserver.user.mail;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;

import com.zyd.game.gameserver.user.item.ItemChangeContext;
import com.zyd.game.gameserver.user.item.UserItemService;
import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.broadcast.BroadcastState;
import com.zyd.game.misc.mail.broadcast.BroadcastStateStore;
import com.zyd.game.misc.mail.broadcast.MailBroadcast;
import com.zyd.game.misc.mail.broadcast.MailBroadcastStore;
import com.zyd.game.misc.storage.DurabilityBarrier;
import com.zyd.game.misc.zone.ZoneUserIdCodec;

/** 全服/区服邮件的可见性、已读与领取；模板在 platform_gm，个人状态在玩家分片。 */
public final class BroadcastMailboxService {

    /** 广播读取故障：普通邮件仍可用，但响应必须显式带这个状态。 */
    public static final String STATUS_UNAVAILABLE = "mailBroadcastUnavailable";

    private final MailBroadcastStore templates;
    private final BroadcastStateStore states;
    private final UserItemService items;
    private final DurabilityBarrier<Long> durabilityBarrier;
    private final MailboxService.SerialRunner serialRunner;
    private final LongSupplier clockMs;
    private final LongUnaryOperator registerTimeMs;

    public BroadcastMailboxService(MailBroadcastStore templates, BroadcastStateStore states,
                                   UserItemService items, DurabilityBarrier<Long> durabilityBarrier,
                                   MailboxService.SerialRunner serialRunner, LongSupplier clockMs,
                                   LongUnaryOperator registerTimeMs) {
        this.templates = templates;
        this.states = states;
        this.items = items;
        this.durabilityBarrier = durabilityBarrier;
        this.serialRunner = serialRunner;
        this.clockMs = clockMs;
        this.registerTimeMs = registerTimeMs;
    }

    public record Inbox(List<Mail> mails, int unclaimed, String status) {
    }

    /** 红点只数当前用户可见且可领的模板；模板库故障时返回 empty，由调用方保留普通邮件计数。 */
    public Optional<Integer> unclaimedCount(long userId) {
        long now = clockMs.getAsLong();
        try {
            List<MailBroadcast> broadcasts = templates.listForOriginZone(
                    ZoneUserIdCodec.originZoneIdOf(userId), now, 200);
            int count = 0;
            for (MailBroadcast b : broadcasts) {
                if (!visibleTo(b, userId, now) || b.terminated()) {
                    continue;
                }
                BroadcastState state = states.find(userId, b.broadcastId()).orElse(null);
                if (state == null || !state.claimed()) {
                    count++;
                }
            }
            return Optional.of(count);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** 合并普通邮件与当前用户可见的广播；模板库失败时返回空广播集并标记降级。 */
    public Inbox inbox(long userId, List<Mail> normal, int normalUnclaimed, int limit) {
        long now = clockMs.getAsLong();
        int zone = ZoneUserIdCodec.originZoneIdOf(userId);
        List<MailBroadcast> broadcasts;
        try {
            broadcasts = templates.listForOriginZone(zone, now, Math.max(limit, 50));
        } catch (RuntimeException e) {
            return new Inbox(normal, normalUnclaimed, STATUS_UNAVAILABLE + ":" + safe(e));
        }
        List<Mail> result = new ArrayList<>(normal);
        int unclaimed = normalUnclaimed;
        Set<Long> loaded = new HashSet<>();
        for (MailBroadcast broadcast : broadcasts) {
            if (!visibleTo(broadcast, userId, now)) {
                continue;
            }
            BroadcastState state = states.find(userId, broadcast.broadcastId())
                    .orElseGet(() -> BroadcastState.unread(userId, broadcast.broadcastId()));
            result.add(toMail(userId, broadcast, state));
            if (!state.claimed() && !broadcast.terminated() && now < broadcast.expireAtMs()) {
                unclaimed++;
            }
            loaded.add(broadcast.broadcastId());
        }
        result.sort(Comparator.comparingLong(Mail::createdAtMs).reversed()
                .thenComparingLong(Mail::mailId).reversed());
        if (result.size() > limit) {
            result = List.copyOf(result.subList(0, limit));
        }
        return new Inbox(result, unclaimed, "broadcasts=" + loaded.size());
    }

    public boolean markRead(long userId, long broadcastId) {
        long now = clockMs.getAsLong();
        MailBroadcast broadcast = templates.find(broadcastId).orElse(null);
        if (broadcast == null || !visibleTo(broadcast, userId, now)) {
            return false;
        }
        return states.markRead(userId, broadcastId, now);
    }

    /** 与普通邮件相同的“先发放、刷盘、后标领取”顺序。 */
    public MailboxService.ClaimResult claim(long userId, long broadcastId) {
        return serialRunner.call(userId, () -> claimInSerial(userId, broadcastId));
    }

    private MailboxService.ClaimResult claimInSerial(long userId, long broadcastId) {
        long now = clockMs.getAsLong();
        MailBroadcast broadcast = templates.find(broadcastId).orElse(null);
        if (broadcast == null || !visibleTo(broadcast, userId, now)) {
            return MailboxService.ClaimResult.of(MailboxService.ClaimOutcome.NOT_FOUND);
        }
        BroadcastState state = states.find(userId, broadcastId)
                .orElseGet(() -> BroadcastState.unread(userId, broadcastId));
        if (state.claimed() || broadcast.terminated() || now >= broadcast.expireAtMs()) {
            return MailboxService.ClaimResult.of(MailboxService.ClaimOutcome.NOT_CLAIMABLE);
        }
        String commandId = broadcast.claimCommandId(userId);
        if (!broadcast.attachments().isEmpty()) {
            List<Item> itemList = broadcast.attachments().stream()
                    .map(a -> new Item(ItemType.ofStorageName(a.type()), a.defineId(), a.amount()))
                    .toList();
            ItemResult result = items.grant(ItemChangeContext.of(userId, ItemChangeReason.MAIL_CLAIM,
                    commandId, itemList));
            if (!result.isSuccess()) {
                return new MailboxService.ClaimResult(MailboxService.ClaimOutcome.GRANT_REJECTED,
                        result, List.of());
            }
            durabilityBarrier.flushOwner(userId);
        }
        states.claim(userId, broadcastId, now, commandId);
        return MailboxService.ClaimResult.claimed(broadcast.attachments());
    }

    private boolean visibleTo(MailBroadcast broadcast, long userId, long now) {
        if (now >= broadcast.expireAtMs()
                || !broadcast.coversOriginZone(ZoneUserIdCodec.originZoneIdOf(userId))) {
            return false;
        }
        if (broadcast.includeFuture()) {
            return true;
        }
        long registeredAt;
        try {
            registeredAt = registerTimeMs.applyAsLong(userId);
        } catch (RuntimeException e) {
            // fail closed：角色库不可用时不能假装他是老角色；调用方会看到不可见而不是误发。
            return false;
        }
        return registeredAt > 0 && registeredAt <= broadcast.createdAtMs();
    }

    private static Mail toMail(long userId, MailBroadcast b, BroadcastState state) {
        return new Mail(b.virtualMailId(), userId, b.type(), b.title(), b.body(), b.attachments(),
                b.operator(), b.reason(), b.createdAtMs(), b.expireAtMs(), state.readAtMs(),
                state.claimedAtMs(), b.terminated() ? b.terminatedAtMs() : null, state.commandId());
    }

    /** 广播 Mail 的 userId 不参与展示；协议只使用虚拟 id。 */
    public static boolean isBroadcastId(long mailId) {
        return mailId < 0;
    }

    public static long broadcastIdOf(long mailId) {
        if (mailId >= 0 || mailId == Long.MIN_VALUE) {
            throw new IllegalArgumentException("不是合法的广播虚拟 mailId：" + mailId);
        }
        return -mailId;
    }

    private static String safe(Throwable e) {
        String message = e.getMessage();
        return message == null ? e.getClass().getSimpleName() : message.replace(' ', '_');
    }
}
