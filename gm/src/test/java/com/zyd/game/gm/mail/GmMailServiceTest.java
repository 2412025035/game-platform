package com.zyd.game.gm.mail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.zyd.game.gm.security.GmOperatorTable;
import com.zyd.game.gm.security.GmSecurityProperties;
import com.zyd.game.gm.user.GmItemScopeException;
import com.zyd.game.gm.user.GmItemScopePolicy;
import com.zyd.game.misc.id.LocalIdGenerator;
import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.misc.mail.outbox.MailOutboxStore;
import com.zyd.game.misc.mail.outbox.OutboxMail;

/**
 * {@link GmMailService} 的语义：<b>先校验、再写 outbox</b>。
 *
 * <h2>为什么值得单独测</h2>
 * 这层的每个拒绝分支都对应一类真实事故：越权发白名单外的道具、公告被撤回（内容被篡改）、
 * 已投递的邮件被「撤回」到只剩 GM 自己看得见。而它们<b>都不会抛异常</b>，
 * 只会安静地做错事 —— 所以每条都要有断言。
 *
 * <h2>邮箱上限去哪了</h2>
 * 上限（未领取数）由投递器判：只有它连得上玩家分片。GM 侧按 outbox 计数会把
 * 「已投递」也算进去，玩家领完也永远「满了」—— 口径是错的，所以这里不测上限。
 */
class GmMailServiceTest {

    private static final String OPERATOR = "alice";
    private static final String BCRYPT = "{bcrypt}$2a$10$placeholder";
    private static final long USER = 1001L;
    private static final long NOW = 1_800_000_000_000L;   // 必须晚于 Id 纪元（2024-01-01）
    private static final long DAY = 24L * 60 * 60 * 1000;

    private final FakeOutbox store = new FakeOutbox();
    private final AtomicLong ids = new AtomicLong(1_000L);

    private GmMailService service(GmSecurityProperties.ItemScope scope) {
        GmItemScopePolicy policy = new GmItemScopePolicy(GmOperatorTable.from(new GmSecurityProperties(
                List.of(new GmSecurityProperties.Operator(OPERATOR, BCRYPT,
                        List.of("GM_OPERATOR"), scope)), GmSecurityProperties.Cors.NONE)));
        return new GmMailService(store, new LocalIdGenerator(1L, () -> NOW), policy, () -> NOW);
    }

    private static GmMailRequest request(MailType type, List<GmMailView.Attachment> attachments) {
        return new GmMailRequest(USER, type.name(), "标题", "正文", attachments, "COMPENSATION", null);
    }

    private static List<GmMailView.Attachment> currency(long amount) {
        return List.of(new GmMailView.Attachment("currency", 1, amount));
    }

    @Test
    void sendWritesOnePendingOutboxRowWithGeneratedId() {
        GmMailService service = service(null);

        GmMailView view = service.send(OPERATOR, request(MailType.ACTIVITY, currency(50)));

        assertTrue(view.outboxId() >= 1_000L, "id 由应用侧生成：" + view.outboxId());
        assertEquals(OPERATOR, view.operator(), "操作员必须来自认证会话参数");
        assertEquals(NOW, view.createdAtMs());
        assertEquals(NOW + 7 * DAY, view.expireAtMs(), "活动邮件默认 7 天过期");
        assertEquals("PENDING", view.deliveryStatus(), "GM 只受理，投递是下一步");
        assertEquals(1, store.rows.size(), "一封邮件只插一行（每人一封，不做一行群发）");
    }

    @Test
    void explicitExpiryWins() {
        GmMailService service = service(null);
        long expireAt = NOW + 3 * DAY;
        GmMailRequest request = new GmMailRequest(USER, "COMPENSATION", "t", "b", currency(1),
                "COMPENSATION", expireAt);

        assertEquals(expireAt, service.send(OPERATOR, request).expireAtMs());
    }

    @Test
    void scopeWhitelistAppliesToAttachmentsToo() {
        // 白名单只允许 prop:9001；这次发 currency:1 → 必须在插入前被拒。
        GmMailService service = service(new GmSecurityProperties.ItemScope(List.of("prop"), List.of(9001), List.of()));

        GmItemScopeException error = assertThrows(GmItemScopeException.class,
                () -> service.send(OPERATOR, request(MailType.COMPENSATION, currency(1))));

        assertTrue(error.getMessage().contains("9001"), "消息要给出允许范围：" + error.getMessage());
        assertTrue(store.rows.isEmpty(), "越权在插入前拦下");
    }

    @Test
    void systemNoticeMayHaveNoAttachmentsButActivityMayNot() {
        GmMailService service = service(null);

        GmMailView notice = service.send(OPERATOR, request(MailType.SYSTEM, List.of()));
        assertNotNull(notice, "系统公告允许无附件");

        assertThrows(IllegalArgumentException.class,
                () -> service.send(OPERATOR, request(MailType.ACTIVITY, List.of())));
    }

    @Test
    void withdrawOnlyBeforeDeliveryAndOnlyForWithdrawableTypes() {
        GmMailService service = service(null);

        GmMailView compensation = service.send(OPERATOR, request(MailType.COMPENSATION, currency(1)));
        GmMailView withdrawn = service.withdraw(compensation.outboxId());
        assertNotNull(withdrawn.withdrawnAtMs(), "撤回后应写撤回时刻");

        GmMailView notice = service.send(OPERATOR, request(MailType.SYSTEM, List.of()));
        GmMailRejectedException notWithdrawable = assertThrows(GmMailRejectedException.class,
                () -> service.withdraw(notice.outboxId()));
        assertEquals(GmMailRejectedException.REASON_TYPE_NOT_WITHDRAWABLE, notWithdrawable.reasonCode());

        GmMailView delivered = service.send(OPERATOR, request(MailType.ACTIVITY, currency(1)));
        store.rows.get(delivered.outboxId()).deliveryStatus = "DELIVERED";
        GmMailRejectedException alreadyDelivered = assertThrows(GmMailRejectedException.class,
                () -> service.withdraw(delivered.outboxId()));
        assertEquals(GmMailRejectedException.REASON_ALREADY_CLAIMED, alreadyDelivered.reasonCode());
        assertTrue(alreadyDelivered.getMessage().contains("投递前"),
                "消息要说清撤回的边界：" + alreadyDelivered.getMessage());
    }

    @Test
    void unknownMailFailsWithReadableMessage() {
        GmMailService service = service(null);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.withdraw(42L));
        assertTrue(error.getMessage().contains("42"), "消息里要带 id：" + error.getMessage());
    }

    @Test
    void unknownTypeIsRejectedByName() {
        GmMailService service = service(null);
        GmMailRequest bad = new GmMailRequest(USER, "PROMO", "t", "b", currency(1), "COMPENSATION", null);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.send(OPERATOR, bad));
        assertTrue(error.getMessage().contains("SYSTEM"), "要列出可选值：" + error.getMessage());
    }

    /** 内存 outbox 替身：只实现本用例用到的行为。 */
    private static final class FakeOutbox implements MailOutboxStore {

        private final Map<Long, MutableRow> rows = new LinkedHashMap<>();

        @Override
        public void insert(long outboxId, MailDraft draft) {
            rows.put(outboxId, new MutableRow(outboxId, draft));
        }

        @Override
        public Optional<OutboxMail> find(long outboxId) {
            MutableRow row = rows.get(outboxId);
            return row == null ? Optional.empty() : Optional.of(row.toOutboxMail());
        }

        @Override
        public List<OutboxMail> listVisible(long userId, long nowMs, int limit) {
            List<OutboxMail> result = new ArrayList<>();
            for (MutableRow row : rows.values()) {
                if (row.draft.userId() == userId && row.withdrawnAtMs == null
                        && row.draft.expireAtMs() > nowMs) {
                    result.add(row.toOutboxMail());
                }
            }
            return result;
        }

        @Override
        public boolean withdraw(long outboxId, long nowMs) {
            MutableRow row = rows.get(outboxId);
            if (row == null || !"PENDING".equals(row.deliveryStatus) || row.withdrawnAtMs != null) {
                return false;
            }
            row.withdrawnAtMs = nowMs;
            return true;
        }

        @Override
        public List<OutboxMail> pending(int limit) {
            List<OutboxMail> result = new ArrayList<>();
            for (MutableRow row : rows.values()) {
                if ("PENDING".equals(row.deliveryStatus) && row.withdrawnAtMs == null) {
                    result.add(row.toOutboxMail());
                }
            }
            return result;
        }

        @Override
        public List<OutboxMail> deliveredAndWithdrawn(int limit) {
            List<OutboxMail> result = new ArrayList<>();
            for (MutableRow row : rows.values()) {
                if ("DELIVERED".equals(row.deliveryStatus) && row.withdrawnAtMs != null) {
                    result.add(row.toOutboxMail());
                }
            }
            return result;
        }

        @Override
        public void markDelivered(long outboxId, long nowMs) {
            MutableRow row = rows.get(outboxId);
            if (row != null) {
                row.deliveryStatus = "DELIVERED";
                row.deliveredAtMs = nowMs;
                row.attemptCount++;
            }
        }

        @Override
        public void markFailed(long outboxId, String error) {
            MutableRow row = rows.get(outboxId);
            if (row != null) {
                row.deliveryStatus = "FAILED";
                row.lastError = error;
                row.attemptCount++;
            }
        }

        @Override
        public void recordAttempt(long outboxId, String error) {
            MutableRow row = rows.get(outboxId);
            if (row != null) {
                row.lastError = error;
                row.attemptCount++;
            }
        }

        @Override
        public void markWithdrawn(long outboxId, long nowMs) {
            MutableRow row = rows.get(outboxId);
            if (row != null) {
                row.deliveryStatus = "WITHDRAWN";
            }
        }
    }

    /** 可变的 outbox 行（替身内部用）。 */
    private static final class MutableRow {

        private final long outboxId;
        private final MailDraft draft;
        private String deliveryStatus = "PENDING";
        private int attemptCount;
        private Long deliveredAtMs;
        private Long withdrawnAtMs;
        private String lastError;

        private MutableRow(long outboxId, MailDraft draft) {
            this.outboxId = outboxId;
            this.draft = draft;
        }

        private OutboxMail toOutboxMail() {
            return new OutboxMail(outboxId, draft.userId(), draft.type(), draft.title(), draft.body(),
                    draft.attachments(), draft.operator(), draft.reason(), draft.createdAtMs(),
                    draft.expireAtMs(), withdrawnAtMs, deliveryStatus, attemptCount, deliveredAtMs, lastError);
        }
    }
}
