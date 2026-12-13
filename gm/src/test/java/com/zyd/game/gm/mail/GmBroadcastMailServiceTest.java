package com.zyd.game.gm.mail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.zyd.game.gm.security.GmOperatorTable;
import com.zyd.game.gm.security.GmSecurityProperties;
import com.zyd.game.gm.user.GmItemScopeException;
import com.zyd.game.gm.user.GmItemScopePolicy;
import com.zyd.game.misc.id.LocalIdGenerator;
import com.zyd.game.misc.mail.broadcast.MailBroadcast;
import com.zyd.game.misc.mail.broadcast.MailBroadcastDraft;
import com.zyd.game.misc.mail.broadcast.MailBroadcastScope;
import com.zyd.game.misc.mail.broadcast.MailBroadcastStore;

class GmBroadcastMailServiceTest {

    private static final String OP = "alice";
    private static final long NOW = 1_800_000_000_000L;
    private static final long DAY = 86_400_000L;

    private final FakeStore store = new FakeStore();
    private final FakeZones zones = new FakeZones();

    private GmItemScopePolicy policy(List<Integer> allowedZones) {
        return new GmItemScopePolicy(GmOperatorTable.from(new GmSecurityProperties(
                List.of(new GmSecurityProperties.Operator(OP, "{bcrypt}x", List.of("GM_OPERATOR"),
                        new GmSecurityProperties.ItemScope(List.of(), List.of(), allowedZones))),
                GmSecurityProperties.Cors.NONE)));
    }

    private GmBroadcastMailService service(List<Integer> allowedZones) {
        return new GmBroadcastMailService(store, zones, policy(allowedZones),
                new LocalIdGenerator(1, () -> NOW), () -> NOW);
    }

    private GmBroadcastMailRequest request(String key, String scope, Long scopeId) {
        return new GmBroadcastMailRequest(key, scope, scopeId, false, "COMPENSATION", "补偿", "正文",
                List.of(new GmMailView.Attachment("currency", 1, 10)), "COMPENSATION", NOW + DAY);
    }

    @Test
    void unitCreationFreezesZonesAndRequestKeyIsIdempotent() {
        zones.unitZones = List.of(18, 17);
        GmBroadcastMailService service = service(List.of(17, 18));

        GmBroadcastMailView first = service.create(OP, request("k1", "UNIT", 18L));
        GmBroadcastMailView retry = service.create(OP, request("k1", "UNIT", 18L));

        assertEquals(List.of(17, 18), first.originZoneIds());
        assertEquals(first.broadcastId(), retry.broadcastId());
        assertEquals(1, store.inserts);
    }

    @Test
    void sameKeyRetryToleratesZoneOrderChange() {
        zones.unitZones = new java.util.ArrayList<>(List.of(18, 17));
        GmBroadcastMailService service = service(List.of(17, 18));
        GmBroadcastMailView first = service.create(OP, request("ordered", "UNIT", 18L));
        zones.unitZones = List.of(17, 18);

        GmBroadcastMailView retry = service.create(OP, request("ordered", "UNIT", 18L));

        assertEquals(first.broadcastId(), retry.broadcastId());
        assertEquals(1, store.inserts);
    }

    @Test
    void sameKeyDifferentScopeIsRejected() {
        GmBroadcastMailService service = service(List.of());
        service.create(OP, request("k1", "ALL", null));
        assertThrows(GmMailRejectedException.class,
                () -> service.create(OP, request("k1", "ZONE", 18L)));
    }

    @Test
    void restrictedOperatorCannotCreateAllOrUnitOutsideWhitelist() {
        GmBroadcastMailService service = service(List.of(18));
        assertThrows(GmItemScopeException.class,
                () -> service.create(OP, request("all", "ALL", null)));

        zones.unitZones = List.of(18, 19);
        assertThrows(GmItemScopeException.class,
                () -> service.create(OP, request("unit", "UNIT", 18L)));
        assertEquals(0, store.inserts);
    }

    @Test
    void emptyUnitFailsClosedInsteadOfBecomingAll() {
        zones.unitZones = List.of();
        GmBroadcastMailService service = service(List.of());
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.create(OP, request("empty", "UNIT", 18L)));
        assertTrue(error.getMessage().contains("没有任何原始区"));
        assertEquals(0, store.inserts);
    }

    private static final class FakeZones implements GmMailZoneDirectory {
        private List<Integer> unitZones = List.of();

        @Override
        public List<Integer> zonesOfUnit(int unitId) {
            return unitZones;
        }

        @Override
        public List<ZoneOption> listZones() {
            return List.of();
        }

        @Override
        public List<UnitOption> listUnits() {
            return List.of();
        }
    }

    private static final class FakeStore implements MailBroadcastStore {
        private final List<MailBroadcast> rows = new ArrayList<>();
        private int inserts;
        private long nextId = 100;

        @Override
        public Optional<MailBroadcast> findByIdempotencyKey(String operator, String key) {
            return rows.stream().filter(r -> r.operator().equals(operator)
                    && r.idempotencyKey().equals(key)).findFirst();
        }

        @Override
        public Optional<MailBroadcast> find(long id) {
            return rows.stream().filter(r -> r.broadcastId() == id).findFirst();
        }

        @Override
        public void insert(long id, String operator, MailBroadcastDraft d) {
            inserts++;
            List<Integer> zoneIds = d.scopeType() == MailBroadcastScope.ALL
                    ? List.of() : d.originZoneIds();
            rows.add(new MailBroadcast(id, operator, d.idempotencyKey(), d.payloadDigest(),
                    d.scopeType(), d.scopeId(), d.includeFuture(), d.type(), d.title(), d.body(),
                    d.attachments(), d.reason(), d.createdAtMs(), d.expireAtMs(), false, null, zoneIds));
        }

        @Override
        public boolean terminate(long id, long now) {
            return true;
        }

        @Override
        public List<MailBroadcast> listForOriginZone(int zone, long now, int limit) {
            return rows;
        }
    }
}
