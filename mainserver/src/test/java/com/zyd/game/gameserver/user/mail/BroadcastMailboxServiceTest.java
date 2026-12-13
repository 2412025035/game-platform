package com.zyd.game.gameserver.user.mail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.misc.mail.broadcast.BroadcastState;
import com.zyd.game.misc.mail.broadcast.BroadcastStateStore;
import com.zyd.game.misc.mail.broadcast.MailBroadcast;
import com.zyd.game.misc.mail.broadcast.MailBroadcastDraft;
import com.zyd.game.misc.mail.broadcast.MailBroadcastScope;
import com.zyd.game.misc.mail.broadcast.MailBroadcastStore;

public class BroadcastMailboxServiceTest {

    private static final long USER = 180_000_001L;
    private static final long NOW = 1_800_000_000_000L;
    private static final long DAY = 86_400_000L;

    @Test
    public void virtualIdMustStayNegativeAndDecodeExactly() {
        assertTrue(BroadcastMailboxService.isBroadcastId(-42));
        assertFalse(BroadcastMailboxService.isBroadcastId(42));
        assertEquals(42L, BroadcastMailboxService.broadcastIdOf(-42));
    }

    @Test
    public void oldCharacterSeesBroadcastButFutureCharacterDoesNotUnlessIncluded() {
        FakeTemplates templates = new FakeTemplates();
        templates.rows.add(broadcast(7, false, MailBroadcastScope.ALL, List.of()));
        FakeStates states = new FakeStates();
        BroadcastMailboxService oldUser = service(templates, states, NOW - DAY);
        BroadcastMailboxService newUser = service(templates, states, NOW + DAY);

        assertEquals(1, oldUser.inbox(USER, List.of(), 0, 50).mails().size());
        assertEquals(0, newUser.inbox(USER, List.of(), 0, 50).mails().size());

        templates.rows.set(0, broadcast(7, true, MailBroadcastScope.ALL, List.of()));
        assertEquals(1, newUser.inbox(USER, List.of(), 0, 50).mails().size());
    }

    @Test
    public void frozenZoneControlsVisibilityAndTerminatedStopsClaim() {
        FakeTemplates templates = new FakeTemplates();
        templates.rows.add(broadcast(9, true, MailBroadcastScope.ZONE, List.of(17)));
        BroadcastMailboxService service = service(templates, new FakeStates(), NOW);

        assertTrue("18 服玩家不在 17 服冻结范围",
                service.inbox(USER, List.of(), 0, 50).mails().isEmpty());

        templates.rows.set(0, broadcast(9, true, MailBroadcastScope.ZONE, List.of(18)));
        assertEquals(1, service.inbox(USER, List.of(), 0, 50).mails().size());

        templates.rows.set(0, terminated(broadcast(9, true, MailBroadcastScope.ZONE, List.of(18))));
        assertEquals(MailboxService.ClaimOutcome.NOT_CLAIMABLE, service.claim(USER, 9).outcome());
    }

    @Test
    public void broadcastMailAcceptsNegativeVirtualId() {
        MailBroadcast broadcast = broadcast(3, true, MailBroadcastScope.ALL, List.of());
        Mail mail = new Mail(-3, USER, broadcast.type(), broadcast.title(), broadcast.body(),
                broadcast.attachments(), broadcast.operator(), broadcast.reason(),
                broadcast.createdAtMs(), broadcast.expireAtMs(), null, null, null,
                broadcast.claimCommandId(USER));
        assertEquals(-3L, mail.mailId());
        assertEquals("broadcast:3:" + USER, mail.claimCommandId());
    }

    private BroadcastMailboxService service(MailBroadcastStore templates, BroadcastStateStore states,
                                            long registeredAt) {
        return new BroadcastMailboxService(templates, states, null, userId -> true,
                (userId, work) -> work.get(), () -> NOW, userId -> registeredAt);
    }

    private static MailBroadcast broadcast(long id, boolean future, MailBroadcastScope scope,
                                           List<Integer> zones) {
        return new MailBroadcast(id, "op", "k" + id, "digest", scope, 18L, future,
                MailType.COMPENSATION, "广播", "正文", List.<MailAttachment>of(), "COMPENSATION",
                NOW - DAY, NOW + DAY, false, null, zones);
    }

    private static MailBroadcast terminated(MailBroadcast b) {
        return new MailBroadcast(b.broadcastId(), b.operator(), b.idempotencyKey(), b.payloadDigest(),
                b.scopeType(), b.scopeId(), b.includeFuture(), b.type(), b.title(), b.body(),
                b.attachments(), b.reason(), b.createdAtMs(), b.expireAtMs(), true, NOW,
                b.originZoneIds());
    }

    private static final class FakeTemplates implements MailBroadcastStore {
        private final List<MailBroadcast> rows = new ArrayList<>();

        @Override public Optional<MailBroadcast> findByIdempotencyKey(String o, String k) {
            return Optional.empty();
        }
        @Override public Optional<MailBroadcast> find(long id) {
            return rows.stream().filter(r -> r.broadcastId() == id).findFirst();
        }
        @Override public void insert(long id, String o, MailBroadcastDraft d) {
        }
        @Override public boolean terminate(long id, long now) {
            return true;
        }
        @Override public List<MailBroadcast> listForOriginZone(int zone, long now, int limit) {
            return rows;
        }
    }

    private static final class FakeStates implements BroadcastStateStore {
        @Override public List<BroadcastState> findAll(long user, java.util.Collection<Long> ids) {
            return List.of();
        }
        @Override public Optional<BroadcastState> find(long user, long id) {
            return Optional.empty();
        }
        @Override public boolean markRead(long user, long id, long now) {
            return true;
        }
        @Override public boolean claim(long user, long id, long now, String cmd) {
            return true;
        }
    }
}
