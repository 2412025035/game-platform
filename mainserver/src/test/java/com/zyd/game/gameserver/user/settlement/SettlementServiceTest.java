package com.zyd.game.gameserver.user.settlement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.Test;

import com.zyd.game.rpc.settlement.SettlementApplyReply;
import com.zyd.game.rpc.settlement.SettlementApplyRequest;

/**
 * {@link SettlementService}：首次入账、重投幂等（同一 roundId 重投 5 次积分只变一次）、
 * 同键换内容拒绝、并发写冲突回查、入库异常不折成成功。
 */
public class SettlementServiceTest {

    private final InMemoryRecordStore records = new InMemoryRecordStore();

    private final List<Long> scoreCalls = new ArrayList<>();

    private long total;

    private final SettlementService service = new SettlementService(records, (userId, delta) -> {
        scoreCalls.add(delta);
        total += delta;
        return total;
    }, () -> 1_700_000_000_000L);

    private static SettlementApplyRequest request(long userId, long delta) {
        return new SettlementApplyRequest("room-1#1", "room-1", "doudizhu", userId, 0, delta, 0, "地主胜",
                new byte[0]);
    }

    @Test
    public void firstApplyWritesRecordAndScores() {
        SettlementApplyReply reply = service.apply(request(101L, 30L));

        assertTrue(reply.applied());
        assertEquals("OK", reply.reason());
        assertEquals(30L, reply.scoreAfter());
        assertEquals(List.of(30L), scoreCalls);
        assertEquals(1, records.rows.size());
        assertEquals(1_700_000_000_000L, records.rows.values().iterator().next().appliedAtMs());
    }

    @Test
    public void redeliveredFiveTimesScoresOnlyOnce() {
        SettlementApplyRequest request = request(101L, 30L);

        List<SettlementApplyReply> replies = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            replies.add(service.apply(request));
        }

        assertTrue("第一次必须真入账", replies.get(0).applied());
        for (int i = 1; i < 5; i++) {
            assertFalse("之后每次都是重复投递，不能再加分：" + replies.get(i), replies.get(i).applied());
            assertEquals("DUPLICATE", replies.get(i).reason());
        }
        assertEquals("P3 验收：同一 roundId 重投 5 次，玩家积分只变一次", 30L, total);
        assertEquals(1, scoreCalls.size());
        assertEquals(1, records.rows.size());
    }

    @Test
    public void sameKeyWithDifferentDeltaIsRejectedAsConflict() {
        service.apply(request(101L, 30L));

        SettlementApplyReply reply = service.apply(request(101L, -30L));

        assertFalse(reply.applied());
        assertEquals("COMMAND_CONFLICT", reply.reason());
        assertEquals("冲突时绝不能加分", 30L, total);
        assertEquals(1, scoreCalls.size());
    }

    @Test
    public void differentRoundsForSameUserBothApply() {
        service.apply(new SettlementApplyRequest("room-1#1", "room-1", "doudizhu", 101L, 0, 10L, 0, "", null));
        SettlementApplyReply second = service.apply(
                new SettlementApplyRequest("room-1#2", "room-1", "doudizhu", 101L, 0, 20L, 0, "", null));

        assertTrue(second.applied());
        assertEquals(30L, total);
        assertEquals(2, records.rows.size());
    }

    @Test
    public void sameRoundForDifferentUsersAppliesEach() {
        service.apply(request(101L, 10L));
        service.apply(request(102L, 20L));

        assertEquals(30L, total);
        assertEquals(2, records.rows.size());
    }

    @Test
    public void writeRaceRereadsAndReportsDuplicate() {
        // 查的时候没有，写的时候已经有了：模拟两次并发入账。
        records.racedRow = new SettlementRecordStore.Record("room-1#1", 101L, "room-1", "doudizhu", 0, 30L, 1L);
        records.conflictOnce = true;

        SettlementApplyReply reply = service.apply(request(101L, 30L));

        assertFalse("并发冲突不能当成功", reply.applied());
        assertEquals("DUPLICATE", reply.reason());
        assertEquals("冲突分支绝不能加分", 0L, total);
        assertTrue(scoreCalls.isEmpty());
    }

    @Test
    public void writeRaceWithDifferentDeltaIsRejected() {
        records.racedRow = new SettlementRecordStore.Record("room-1#1", 101L, "room-1", "doudizhu", 0, -30L, 1L);
        records.conflictOnce = true;

        assertEquals("COMMAND_CONFLICT", service.apply(request(101L, 30L)).reason());
        assertTrue(scoreCalls.isEmpty());
    }

    @Test
    public void unresolvableConflictPropagatesInsteadOfScoring() {
        records.conflictOnce = true; // 冲突但没有回查到记录：只能上抛
        assertThrows(SettlementRecordConflictException.class, () -> service.apply(request(101L, 30L)));
        assertTrue("上抛时也绝不能加分", scoreCalls.isEmpty());
    }

    @Test
    public void scoringFailurePropagatesAfterRecordWritten() {
        SettlementService failing = new SettlementService(records, (userId, delta) -> {
            throw new IllegalStateException("db down");
        });

        assertThrows(IllegalStateException.class, () -> failing.apply(request(101L, 30L)));
        assertEquals("先记账后加分：失败留下「有记录、分没加」，可对账发现", 1, records.rows.size());
    }

    @Test
    public void nullRequestIsRejected() {
        assertEquals("BAD_REQUEST", service.apply(null).reason());
    }

    /** 内存记录口：可注入一次写冲突与一条「并发已写入」的行。 */
    private static final class InMemoryRecordStore implements SettlementRecordStore {
        private final ConcurrentHashMap<String, Record> rows = new ConcurrentHashMap<>();
        private boolean conflictOnce;
        private Record racedRow;

        @Override
        public Optional<Record> find(long userId, String roundId) {
            return Optional.ofNullable(rows.get(roundId + "/" + userId));
        }

        @Override
        public void save(Record record) {
            if (conflictOnce) {
                conflictOnce = false;
                if (racedRow != null) {
                    rows.put(racedRow.roundId() + "/" + racedRow.userId(), racedRow);
                }
                throw new SettlementRecordConflictException(record.roundId(), record.userId(), "duplicate key");
            }
            Record previous = rows.putIfAbsent(record.roundId() + "/" + record.userId(), record);
            if (previous != null) {
                throw new SettlementRecordConflictException(record.roundId(), record.userId(), "duplicate key");
            }
        }
    }
}
