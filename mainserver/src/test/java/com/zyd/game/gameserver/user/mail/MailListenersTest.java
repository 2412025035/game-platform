package com.zyd.game.gameserver.user.mail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.Test;

import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.protobuf.support.Message;

/**
 * 邮件命令的<b>下行字段</b>（{@link MailListeners} 里的纯函数）。
 *
 * <h2>为什么这些函数要单独测</h2>
 * 它们决定客户端看到什么，而它们出错时服务端<b>一点异常都没有</b>：
 * <ul>
 *   <li>{@code claimable} 算错 → 按钮亮着但点了回 {@code NOT_CLAIMABLE}，
 *       玩家反复点、服务端日志里全是「不可领」，看起来像客户端 bug；</li>
 *   <li>{@code read}/{@code claimed} 混用 → 未读红点消不掉（或相反的「看过的信永远红」）；</li>
 *   <li>{@code limit} 兜底写错 → 空列表，玩家以为邮箱被清空；</li>
 *   <li>{@code mailIds} 缺失时抛 NPE → 一条「打开全部已读」的请求把会话打成 ERROR。</li>
 * </ul>
 * 用假消息（{@code HashMessage}），不建引擎、不发网络包。
 */
public class MailListenersTest {

    private static final long USER = 8001L;
    private static final long MAIL_ID = 9001L;
    private static final long T0 = 1_700_000_000_000L;
    private static final long DAY = 24L * 60 * 60 * 1000;

    /** 可领邮件：{@code claimable} 必须由服务端算好（未领 + 未撤回 + 未过期）。 */
    @Test
    public void claimableIsComputedByServerClock() {
        Mail mail = mail(T0, T0 + DAY, null, null);
        assertTrue("未领、未撤回、未过期 → 可领", MailListeners.toEntry(mail, T0 + 1_000L).getBool("claimable"));
        assertFalse("刚好到过期时刻就不再可领（与 Mail.claimableAt 同一判据）",
                MailListeners.toEntry(mail, T0 + DAY).getBool("claimable"));
    }

    /** 已读与已领取是两件事：看过没领是常态，界面要能分别显示。 */
    @Test
    public void readAndClaimedAreIndependent() {
        Mail readNotClaimed = mail(T0, T0 + DAY, T0 + 5L, null);
        Message entry = MailListeners.toEntry(readNotClaimed, T0 + 1_000L);
        assertTrue(entry.getBool("read"));
        assertFalse(entry.getBool("claimed"));
        assertTrue("已读但没领 → 仍然可领（红点消了，附件还在）", entry.getBool("claimable"));

        Mail claimedNotRead = mail(T0, T0 + DAY, null, T0 + 5L);
        Message claimed = MailListeners.toEntry(claimedNotRead, T0 + 1_000L);
        assertFalse(claimed.getBool("read"));
        assertTrue(claimed.getBool("claimed"));
        assertFalse("已领 → 不能再领（哪怕还没读过）", claimed.getBool("claimable"));
    }

    /** {@code limit} 的三条兜底：没写、0、负数都落到默认值，只有正数被采用。 */
    @Test
    public void limitFallsBackToServerDefault() {
        assertEquals(MailboxService.DEFAULT_PAGE_SIZE, MailListeners.readLimit(Message.create()));

        Message zero = Message.create();
        zero.putInt("limit", 0);
        assertEquals(MailboxService.DEFAULT_PAGE_SIZE, MailListeners.readLimit(zero));

        Message negative = Message.create();
        negative.putInt("limit", -3);
        assertEquals(MailboxService.DEFAULT_PAGE_SIZE, MailListeners.readLimit(negative));

        Message ok = Message.create();
        ok.putInt("limit", 7);
        assertEquals(7, MailListeners.readLimit(ok));
    }

    /**
     * {@code mailIds} 缺失时返回空表，<b>不抛</b>。
     *
     * <p>这条挡的是「repeated 字段不能走 {@code hasValue}」那个坑：
     * protobuf 实现里对 repeated 调 {@code hasValue} 会抛 {@link IllegalArgumentException}，
     * 一条「全部标记已读」的空请求就会变成会话级 ERROR。
     */
    @Test
    public void missingMailIdsIsEmptyNotException() {
        assertEquals(0, MailListeners.readMailIds(Message.create()).size());

        Message request = Message.create();
        request.putList("mailIds", List.of(11L, 12L, 13L));
        List<Long> ids = MailListeners.readMailIds(request);
        assertEquals(List.of(11L, 12L, 13L), ids);
    }

    /** 拒绝原因要进 {@code status}，否则玩家只能看到「领取失败」。 */
    @Test
    public void statusCarriesGrantRejectReason() {
        assertEquals("CLAIMED", MailListeners.statusOf(
                new MailboxService.ClaimResult(MailboxService.ClaimOutcome.CLAIMED, null, List.of())));
        assertEquals("GRANT_REJECTED:" + ItemResult.EXCEED_LIMIT.name(), MailListeners.statusOf(
                new MailboxService.ClaimResult(MailboxService.ClaimOutcome.GRANT_REJECTED,
                        ItemResult.EXCEED_LIMIT, List.of())));
    }

    /** 附件条目保持仓储给的顺序与数值（界面按它排版「获得了 X」）。 */
    @Test
    public void attachmentEntriesKeepOrderAndValues() {
        List<Message> entries = MailListeners.toAttachmentEntries(List.of(
                new MailAttachment("currency", 11, 100L),
                new MailAttachment("prop", 22, 3L)));
        assertEquals(2, entries.size());
        assertEquals("currency", entries.get(0).getString("type"));
        assertEquals(11, entries.get(0).getInt("defineId"));
        assertEquals(100L, entries.get(0).getLong("amount"));
        assertEquals("prop", entries.get(1).getString("type"));
        assertEquals(22, entries.get(1).getInt("defineId"));
        assertEquals(3L, entries.get(1).getLong("amount"));
    }

    /** 列表顺序照抄仓储（发送时刻倒序）：这里只证明「没被重排」。 */
    @Test
    public void entriesKeepRepositoryOrder() {
        List<Message> entries = MailListeners.toEntries(List.of(
                mail(MAIL_ID, T0 + DAY, null, null),
                mail(MAIL_ID - 1, T0 + DAY, null, null)), T0);
        assertEquals(2, entries.size());
        assertEquals(MAIL_ID, entries.get(0).getLong("mailId"));
        assertEquals(MAIL_ID - 1, entries.get(1).getLong("mailId"));
    }

    /** 四种领取结论 + 「结果未知」的线上字符串是契约（客户端按它分支），改名等于改协议。 */
    @Test
    public void outcomeNamesAreWireContract() {
        assertEquals("CLAIMED", MailboxService.ClaimOutcome.CLAIMED.name());
        assertEquals("NOT_CLAIMABLE", MailboxService.ClaimOutcome.NOT_CLAIMABLE.name());
        assertEquals("NOT_FOUND", MailboxService.ClaimOutcome.NOT_FOUND.name());
        assertEquals("GRANT_REJECTED", MailboxService.ClaimOutcome.GRANT_REJECTED.name());
        assertEquals("CLAIM_UNKNOWN", MailListeners.OUTCOME_BUSY);
        assertEquals("mailDisabled", MailListeners.STATUS_DISABLED);
    }

    /** cmd 号也是契约：改了要同步 {@code game-platform/proto/com/zyd/game/gameserver/user/mail/mapping/mail.xml}（有专门的守卫用例）。 */
    @Test
    public void cmdNumbersAreWireContract() {
        assertEquals("90_2_0", MailListeners.CMD_LIST);
        assertEquals("90_2_1", MailListeners.CMD_READ);
        assertEquals("90_2_2", MailListeners.CMD_CLAIM);
    }

    private static Mail mail(long mailId, long expireAtMs, Long readAtMs, Long claimedAtMs) {
        return new Mail(mailId, USER, MailType.ACTIVITY, "标题", "正文",
                List.of(new MailAttachment("currency", 11, 100L)),
                "gm", "补偿", T0, expireAtMs, readAtMs, claimedAtMs, null);
    }
}
