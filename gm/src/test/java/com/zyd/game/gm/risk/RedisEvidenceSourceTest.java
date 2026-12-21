package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.zyd.game.risk.RiskEntitySignal;
import com.zyd.game.risk.RiskSignalReader;

/**
 * 决策面的证据来源：从索引读实体、按类型转换、坏数据跳过。
 */
class RedisEvidenceSourceTest {

    @Test
    void convertsSignalsToEvidenceAndSkipsZeros() {
        RiskSignalReader reader = (type, id) -> switch (id) {
            case "1" -> Optional.of(new RiskEntitySignal(type, id, "gs", 1L, 0, 0, 40, 0, 15, 18, "BASIC"));
            case "2" -> Optional.of(new RiskEntitySignal(type, id, "gs", 1L, 0, 0, 0, 0, 0, -1, "BASIC"));
            default -> Optional.empty();
        };
        List<RiskEvidence> evidence = new RedisEvidenceSource(reader,
                () -> List.of(new String[] { "u", "1" }, new String[] { "u", "2" },
                        new String[] { "u", "3" })).get();
        // 2 全零、3 不存在：都不产生证据。
        assertEquals(1, evidence.size());
        assertEquals("1", evidence.get(0).entityId());
        assertEquals(40, evidence.get(0).throttleHits());
        assertEquals(15, evidence.get(0).maxRepeat());
    }

    @Test
    void unknownEntityTypeIsSkipped() {
        assertNull(RedisEvidenceSource.toEvidence(
                new RiskEntitySignal("z", "1", "gs", 1L, 0, 0, 5, 0, 0, -1, "BASIC")));
    }

    @Test
    void trustedTierIsCarriedThrough() {
        RiskEvidence evidence = RedisEvidenceSource.toEvidence(
                new RiskEntitySignal("d", "abc", "ls", 1L, 12, 0, 0, 0, 0, -1, "TRUSTED"));
        assertEquals(TrustTier.TRUSTED, evidence.trustTier());
        assertEquals(EntityType.DEVICE, evidence.entityType());
    }

    @Test
    void emptyEntityListDoesNotTouchStorage() {
        AtomicInteger reads = new AtomicInteger();
        RiskSignalReader reader = (type, id) -> {
            reads.incrementAndGet();
            return Optional.empty();
        };
        assertTrue(new RedisEvidenceSource(reader, List::of).get().isEmpty());
        assertEquals(0, reads.get());
    }

    @Test
    void malformedReaderResultsAreSkippedWithoutStoppingTheRound() {
        RiskSignalReader reader = (type, id) -> id.equals("bad") ? Optional.empty()
                : Optional.of(new RiskEntitySignal(type, id, "gs", 1L, 0, 0, 50, 0, 0, -1, "BASIC"));
        List<RiskEvidence> evidence = new RedisEvidenceSource(reader,
                () -> List.of(new String[] { "u", "bad" }, new String[] { "u", "ok" })).get();
        assertEquals(1, evidence.size());
        assertEquals("ok", evidence.get(0).entityId());
    }
}
