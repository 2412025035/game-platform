package com.zyd.game.gameserver.peer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.Optional;

import org.junit.Test;

import com.zyd.game.gameserver.user.settlement.SettlementRecordStore;
import com.zyd.game.gameserver.user.settlement.SettlementService;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.settlement.SettlementApplyCodec;
import com.zyd.game.rpc.settlement.SettlementApplyReply;
import com.zyd.game.rpc.settlement.SettlementApplyRequest;
import com.zyd.game.rpc.settlement.SettlementCalls;

/**
 * {@link PeerSettlementApplyOperation}：未装配服务时是「不可用」而不是业务拒绝、
 * 正常入账、重投返回 DUPLICATE、坏载荷被拒绝、存储异常原样上抛。
 */
public class PeerSettlementApplyOperationTest {

    private static final SettlementApplyCodec CODEC = new SettlementApplyCodec();

    private static SettlementApplyRequest request() {
        return new SettlementApplyRequest("room-1#1", "room-1", "doudizhu", 101L, 0, 30L, 0, "地主胜",
                new byte[] {1});
    }

    private static byte[] payload(SettlementApplyRequest request) {
        return CODEC.encodeRequest(new Object[] {request});
    }

    private static SettlementApplyReply invoke(Map<String, PeerCallHandler> handlers, byte[] payload)
            throws Exception {
        PeerCallHandler handler = handlers.get(SettlementCalls.OPERATION_APPLY);
        return (SettlementApplyReply) CODEC.decodeReply(
                handler.handle(new PeerCall(SettlementCalls.OPERATION_APPLY, Map.of(), payload)).payload());
    }

    @Test
    public void missingServiceIsUnavailableNotBusinessRejection() {
        Map<String, PeerCallHandler> handlers = PeerSettlementApplyOperation.bind(() -> null);

        PeerCallRejectedException rejected = assertThrows(PeerCallRejectedException.class,
                () -> invoke(handlers, payload(request())));
        assertEquals("装配缺失是部署故障：回 REJECTED 会让跨服把这局归档成已处理", "SETTLEMENT_SERVICE_NOT_AVAILABLE",
                rejected.reason());
    }

    @Test
    public void nullLookupIsAlsoUnavailable() {
        Map<String, PeerCallHandler> handlers = PeerSettlementApplyOperation.bind(null);
        assertThrows(PeerCallRejectedException.class, () -> invoke(handlers, payload(request())));
    }

    @Test
    public void appliesThenReportsDuplicateOnRedelivery() throws Exception {
        SettlementService service = new SettlementService(new MemoryStore(), (userId, delta) -> delta);
        Map<String, PeerCallHandler> handlers = PeerSettlementApplyOperation.bind(() -> service);

        SettlementApplyReply first = invoke(handlers, payload(request()));
        assertTrue(first.applied());
        assertEquals("OK", first.reason());

        for (int i = 0; i < 5; i++) {
            SettlementApplyReply again = invoke(handlers, payload(request()));
            assertEquals("DUPLICATE", again.reason());
            assertTrue(!again.applied());
        }
    }

    @Test
    public void malformedPayloadIsRejectedByCodec() {
        Map<String, PeerCallHandler> handlers = PeerSettlementApplyOperation.bind(() -> null);
        assertThrows(IllegalArgumentException.class, () -> invoke(handlers, new byte[] {1, 2, 3}));
    }

    @Test
    public void storeFailurePropagatesAsFailure() {
        SettlementService service = new SettlementService(new MemoryStore() {
            @Override
            public void save(Record record) {
                throw new IllegalStateException("db down");
            }
        }, (userId, delta) -> delta);
        Map<String, PeerCallHandler> handlers = PeerSettlementApplyOperation.bind(() -> service);

        assertThrows("存储异常必须是 FAILED：调用方按原幂等键重试，不能当成已处理",
                IllegalStateException.class, () -> invoke(handlers, payload(request())));
    }

    /** 最小记录口：只按 (roundId, userId) 判重。 */
    private static class MemoryStore implements SettlementRecordStore {
        private final Map<String, Record> rows = new java.util.HashMap<>();

        @Override
        public Optional<Record> find(long userId, String roundId) {
            return Optional.ofNullable(rows.get(roundId + "/" + userId));
        }

        @Override
        public void save(Record record) {
            rows.put(record.roundId() + "/" + record.userId(), record);
        }
    }
}
