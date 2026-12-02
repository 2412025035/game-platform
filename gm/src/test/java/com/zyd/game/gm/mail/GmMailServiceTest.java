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

import com.zyd.game.gm.user.GmItemScopePolicy;
import com.zyd.game.gm.security.GmOperatorTable;
import com.zyd.game.gm.security.GmSecurityProperties;
import com.zyd.game.gm.user.GmItemScopeException;
import com.zyd.game.misc.id.LocalIdGenerator;
import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.misc.mail.MailboxStore;

/**
 * {@link GmMailService} 的语义：<b>先校验、再插入</b>。
 *
 * <h2>为什么值得单独测</h2>
 * 这层的每个拒绝分支都对应一类真实事故：邮箱满了还发（玩家永远收不到）、
 * 越权发白名单外的道具、公告被撤回（内容被篡改）、已领取还能撤回（等于扣款）。
 * 而它们<b>都不会抛异常</b>，只会安静地做错事 —— 所以每条都要有断言。
 */
class GmMailServiceTest {

    private static final String OPERATOR = "alice";
    private static final String BCRYPT = "{bcrypt}$2a$10$placeholder";
    private static final long USER = 1001L;
    private static final long NOW = 1_800_000_000_000L;   // 必须晚于 Id 纪元（2024-01-01）
    private static final long DAY = 24L * 60 * 60 * 1000;

    private final FakeStore store = new FakeStore();
    private final AtomicLong ids = new AtomicLong(1_000L);

    private GmMailService service(GmSecurityProperties.ItemScope scope, int limit) {
        GmItemScopePolicy policy = new GmItemScopePolicy(GmOperatorTable.from(new GmSecurityProperties(
                List.of(new GmSecurityProperties.Operator(OPERATOR, BCRYPT,
                        List.of("GM_OPERATOR"), scope)), GmSecurityProperties.Cors.NONE)));
        return new GmMailService(store, new LocalIdGenerator(1L, () -> NOW), policy, limit,
                () -> NOW);
    }

    private static GmMailRequest request(MailType type, List<GmMailView.Attachment> attachments) {
        return new GmMailRequest(USER, type.name(), "标题", "正文", attachments, "COMPENSATION", null);
    }

    private static List<GmMailView.Attachment> currency(long amount) {
        return List.of(new GmMailView.Attachment("currency", 1, amount));
    }

    @Test
    void sendsMailWithGeneratedIdAndTypeDefaultExpiry() {
        GmMailService service = service(null, 500);

        GmMailView view = service.send(OPERATOR, request(MailType.ACTIVITY, currency(50)));

        assertTrue(view.mailId() >= 1_000L, "id 由应用侧生成：" + view.mailId());
        assertEquals(OPERATOR, view.operator(), "操作员必须来自认证会话参数");
        assertEquals(NOW, view.createdAtMs());
        assertEquals(NOW + 7 * DAY, view.expireAtMs(), "活动邮件默认 7 天过期");
        assertEquals(1, store.rows.size(), "一封邮件只插一行（每人一封，不做一行群发）");
    }

    @Test
    void explicitExpiryWins() {
        GmMailService service = service(null, 500);
        long expireAt = NOW + 3 * DAY;
        GmMailRequest request = new GmMailRequest(USER, "COMPENSATION", "t", "b", currency(1),
                "COMPENSATION", expireAt);

        assertEquals(expireAt, service.send(OPERATOR, request).expireAtMs());
    }

    @Test
    void mailboxFullIsRejectedBeforeInsert() {
        GmMailService service = service(null, 2);
        store.unclaimed = 2;

        GmMailRejectedException error = assertThrows(GmMailRejectedException.class,
                () -> service.send(OPERATOR, request(MailType.COMPENSATION, currency(1))));

        assertEquals(GmMailRejectedException.REASON_MAILBOX_FULL, error.reasonCode());
        assertTrue(error.getMessage().contains("2 封"),
                "消息要说清上限与处置方式：" + error.getMessage());
        assertTrue(store.rows.isEmpty(), "被拒时一个字节都不该落库");
    }

    @Test
    void scopeWhitelistAppliesToAttachmentsToo() {
        // 白名单只允许 prop:9001；这次发 currency:1 → 必须在插入前被拒。
        GmMailService service = service(new GmSecurityProperties.ItemScope(List.of("prop"), List.of(9001)), 500);

        GmItemScopeException error = assertThrows(GmItemScopeException.class,
                () -> service.send(OPERATOR, request(MailType.COMPENSATION, currency(1))));

        assertTrue(error.getMessage().contains("9001"), "消息要给出允许范围：" + error.getMessage());
        assertTrue(store.rows.isEmpty(), "越权在插入前拦下");
    }

    @Test
    void systemNoticeMayHaveNoAttachmentsButActivityMayNot() {
        GmMailService service = service(null, 500);

        GmMailView notice = service.send(OPERATOR, request(MailType.SYSTEM, List.of()));
        assertNotNull(notice, "系统公告允许无附件");

        assertThrows(IllegalArgumentException.class,
                () -> service.send(OPERATOR, request(MailType.ACTIVITY, List.of())));
    }

    @Test
    void withdrawOnlyForWithdrawableUnclaimedTypes() {
        GmMailService service = service(null, 500);

        GmMailView compensation = service.send(OPERATOR, request(MailType.COMPENSATION, currency(1)));
        GmMailView withdrawn = service.withdraw(compensation.mailId());
        assertNotNull(withdrawn.withdrawnAtMs(), "撤回后应写撤回时刻");

        GmMailView notice = service.send(OPERATOR, request(MailType.SYSTEM, List.of()));
        GmMailRejectedException notWithdrawable = assertThrows(GmMailRejectedException.class,
                () -> service.withdraw(notice.mailId()));
        assertEquals(GmMailRejectedException.REASON_TYPE_NOT_WITHDRAWABLE, notWithdrawable.reasonCode());

        GmMailView claimed = service.send(OPERATOR, request(MailType.ACTIVITY, currency(1)));
        store.rows.get(claimed.mailId()).claimedAtMs = NOW + 1;
        GmMailRejectedException alreadyClaimed = assertThrows(GmMailRejectedException.class,
                () -> service.withdraw(claimed.mailId()));
        assertEquals(GmMailRejectedException.REASON_ALREADY_CLAIMED, alreadyClaimed.reasonCode());
    }

    @Test
    void unknownMailFailsWithReadableMessage() {
        GmMailService service = service(null, 500);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.withdraw(42L));
        assertTrue(error.getMessage().contains("42"), "消息里要带 id：" + error.getMessage());
    }

    @Test
    void unknownTypeIsRejectedByName() {
        GmMailService service = service(null, 500);
        GmMailRequest bad = new GmMailRequest(USER, "PROMO", "t", "b", currency(1), "COMPENSATION", null);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.send(OPERATOR, bad));
        assertTrue(error.getMessage().contains("SYSTEM"), "要列出可选值：" + error.getMessage());
    }

    /** 内存替身：只实现本用例用到的行为，避免为了测服务层去连真库。 */
    private static final class FakeStore implements MailboxStore {

        private final Map<Long, MutableMail> rows = new LinkedHashMap<>();
        private int unclaimed;

        @Override
        public void insert(Mail mail) {
            MutableMail stored = new MutableMail(mail);
            rows.put(mail.mailId(), stored);
            unclaimed++;
        }

        @Override
        public List<Mail> listVisible(long userId, long nowMs, int limit) {
            List<Mail> result = new ArrayList<>();
            for (MutableMail row : rows.values()) {
                if (row.toMail().userId() == userId && row.withdrawnAtMs == null
                        && row.toMail().expireAtMs() > nowMs) {
                    result.add(row.toMail());
                }
            }
            return result;
        }

        @Override
        public int countUnclaimed(long userId, long nowMs) {
            return unclaimed;
        }

        @Override
        public Optional<Mail> find(long mailId) {
            MutableMail row = rows.get(mailId);
            return row == null ? Optional.empty() : Optional.of(row.toMail());
        }

        @Override
        public boolean markRead(long mailId, long userId, long nowMs) {
            MutableMail row = rows.get(mailId);
            if (row == null || row.withdrawnAtMs != null) {
                return false;
            }
            if (row.readAtMs == null) {
                row.readAtMs = nowMs;
            }
            return true;
        }

        @Override
        public boolean claim(long mailId, long userId, long nowMs) {
            MutableMail row = rows.get(mailId);
            if (row == null || row.claimedAtMs != null || row.withdrawnAtMs != null) {
                return false;
            }
            row.claimedAtMs = nowMs;
            unclaimed = Math.max(0, unclaimed - 1);
            return true;
        }

        @Override
        public boolean withdraw(long mailId, long nowMs) {
            MutableMail row = rows.get(mailId);
            if (row == null || row.claimedAtMs != null || row.withdrawnAtMs != null) {
                return false;
            }
            row.withdrawnAtMs = nowMs;
            unclaimed = Math.max(0, unclaimed - 1);
            return true;
        }

        @Override
        public Optional<Mail> find(long userId, long mailId) {
            MutableMail row = rows.get(mailId);
            return row == null || row.toMail().userId() != userId
                    ? Optional.<Mail>empty() : Optional.of(row.toMail());
        }

        @Override
        public boolean withdraw(long userId, long mailId, long nowMs) {
            MutableMail row = rows.get(mailId);
            if (row == null || row.toMail().userId() != userId) {
                return false;
            }
            return withdraw(mailId, nowMs);
        }
    }

    /** 可变的存储行（替身内部用；真库由 SQL 维护这三列的 NULL 语义）。 */
    private static final class MutableMail {

        private final Mail mail;
        private Long readAtMs;
        private Long claimedAtMs;
        private Long withdrawnAtMs;

        private MutableMail(Mail mail) {
            this.mail = mail;
        }

        private Mail toMail() {
            return new Mail(mail.mailId(), mail.userId(), mail.type(), mail.title(), mail.body(),
                    mail.attachments(), mail.operator(), mail.reason(), mail.createdAtMs(),
                    mail.expireAtMs(), readAtMs, claimedAtMs, withdrawnAtMs);
        }
    }
}
