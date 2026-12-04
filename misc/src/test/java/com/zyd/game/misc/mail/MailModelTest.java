package com.zyd.game.misc.mail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

/**
 * {@link MailAttachments} / {@link MailType} / {@link Mail} / {@link MailDraft} 的纯单元用例：
 * 不需要库、不需要 Spring。
 *
 * <h2>为什么这些边界值得钉住</h2>
 * 邮件这条链路上，**形状错误会变成资产错误**：
 * 附件文本解析错 → 领取时发错物品；类型判断错 → 公告被撤回 / 活动邮件永不过期；
 * 「能否领取」的三条件漏一个 → 并发下重复发放或过期后仍可领。
 */
public class MailModelTest {

    private static MailAttachment row(String type, int defineId, long amount) {
        return new MailAttachment(type, defineId, amount);
    }

    private static Mail mail(long now, MailType type, Long claimedAt, Long withdrawnAt, long expireAt) {
        // createdAt 取 now 之前一点，给「已过期」留出空间（记录自身要求 expireAt > createdAt）
        return new Mail(1L, 7L, type, "t", "b", List.of(row("currency", 1, 1)),
                "ops", "GM_GRANT", now - 1_000L, expireAt, null, claimedAt, withdrawnAt);
    }

    @Test
    public void attachmentsRoundTrip() {
        String text = MailAttachments.format(List.of(row("currency", 1, 50), row("prop", 9001, 2)));
        assertEquals("currency:1:50;prop:9001:2", text);
        assertEquals(List.of(row("currency", 1, 50), row("prop", 9001, 2)), MailAttachments.parse(text));
    }

    @Test
    public void emptyAttachmentsAreNullInDatabase() {
        assertNull("无附件存 NULL（比空串更能表达「没有」）",
                MailAttachments.format(List.of()));
        assertEquals("NULL 解析成空列表", List.of(), MailAttachments.parse(null));
        assertEquals("空串也解析成空列表", List.of(), MailAttachments.parse("   "));
    }

    @Test
    public void brokenAttachmentTextFailsLoudly() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> MailAttachments.parse("currency:1"));
        assertTrue("要指名坏在哪一段：" + error.getMessage(), error.getMessage().contains("currency:1"));

        assertThrows(IllegalStateException.class, () -> MailAttachments.parse("currency:x:1"));
    }

    @Test
    public void attachmentRejectsIllegalValues() {
        assertThrows(IllegalArgumentException.class, () -> row("Currency", 1, 1));
        assertThrows(IllegalArgumentException.class, () -> row("currency", 0, 1));
        assertThrows(IllegalArgumentException.class, () -> row("currency", 1, 0));
        assertThrows(IllegalArgumentException.class, () -> row("currency", 1, -5));
    }

    @Test
    public void typeDecidesDefaultExpiryAndWithdrawability() {
        assertEquals(30L * 24 * 60 * 60 * 1000, MailType.SYSTEM.defaultExpiryMs());
        assertEquals(7L * 24 * 60 * 60 * 1000, MailType.ACTIVITY.defaultExpiryMs());
        assertEquals(30L * 24 * 60 * 60 * 1000, MailType.COMPENSATION.defaultExpiryMs());

        assertTrue("公告不可撤回（撤回公告等于篡改）", !MailType.SYSTEM.withdrawable());
        assertTrue("活动可撤回", MailType.ACTIVITY.withdrawable());
        assertTrue("补偿可撤回", MailType.COMPENSATION.withdrawable());

        assertTrue("只有公告允许无附件", MailType.SYSTEM.allowsNoAttachments());
        assertTrue("活动必须有附件", !MailType.ACTIVITY.allowsNoAttachments());
    }

    @Test
    public void claimableRequiresAllThreeConditions() {
        long now = 1_000L;
        long expireAt = 2_000L;

        assertTrue("三者全空 + 未过期 才能领",
                mail(now, MailType.ACTIVITY, null, null, expireAt).claimableAt(now));
        assertTrue("已领取不能领",
                !mail(now, MailType.ACTIVITY, 1_500L, null, expireAt).claimableAt(now));
        assertTrue("已撤回不能领",
                !mail(now, MailType.ACTIVITY, null, 1_500L, expireAt).claimableAt(now));
        assertTrue("已过期不能领",
                !mail(now, MailType.ACTIVITY, null, null, now - 1).claimableAt(now));
    }

    @Test
    public void claimCommandIdIsDerivedFromUserAndMailId() {
        Mail mail = mail(1_000L, MailType.COMPENSATION, null, null, 2_000L);
        assertEquals("重试永不重复发放的前提：命令身份只由 (userId, mailId) 决定；"
                        + "必须带 userId —— 两个用户都会有 mailId=1",
                "mail:" + mail.userId() + ":1", mail.claimCommandId());
    }

    @Test
    public void withdrawableNeedsTypeAndUnclaimedState() {
        long now = 1_000L;
        long expireAt = 2_000L;

        assertTrue("活动 + 未领取 → 可撤回", mail(now, MailType.ACTIVITY, null, null, expireAt).withdrawable());
        assertTrue("已领取 → 不可撤回", !mail(now, MailType.ACTIVITY, 1_500L, null, expireAt).withdrawable());
        assertTrue("公告 → 类型层面就不可撤回",
                !mail(now, MailType.SYSTEM, null, null, expireAt).withdrawable());
    }

    @Test
    public void draftRejectsNonPositiveWindowAndMissingAttachments() {
        assertThrows("过期必须晚于发送", IllegalArgumentException.class,
                () -> new MailDraft(7L, MailType.ACTIVITY, "t", "b",
                        List.of(row("currency", 1, 1)), "ops", "GM_GRANT", 2_000L, 2_000L));
        assertThrows("活动必须带附件", IllegalArgumentException.class,
                () -> new MailDraft(7L, MailType.ACTIVITY, "t", "b", List.of(),
                        "ops", "GM_GRANT", 1_000L, 2_000L));
        // 公告允许无附件
        new MailDraft(7L, MailType.SYSTEM, "维护公告", "今晚 22:00 停机", List.of(),
                "ops", "SYSTEM_NOTICE", 1_000L, 2_000L);
    }

    @Test
    public void mailRejectsExpiredBeforeCreated() {
        assertThrows(IllegalArgumentException.class,
                () -> new Mail(1L, 7L, MailType.SYSTEM, "t", "", List.of(),
                        "ops", "R", 2_000L, 1_000L, null, null, null));
    }
}
