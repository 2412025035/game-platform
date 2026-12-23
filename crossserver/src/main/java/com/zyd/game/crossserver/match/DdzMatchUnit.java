package com.zyd.game.crossserver.match;

import java.util.List;

import com.zyd.game.crossserver.WarZoneUnit;
import com.zyd.game.misc.match.MatchIntent;
import com.zyd.game.misc.match.MatchQueueStore;
import com.zyd.game.misc.match.Matchmaker;
import com.zyd.game.misc.match.RedisMatchQueueStore;
import com.zyd.game.misc.match.StoredMatchIntent;
import com.zyd.game.rpc.match.MatchCalls;
import com.zyd.game.rpc.match.MatchCancelCodec;
import com.zyd.game.rpc.match.MatchCancelReply;
import com.zyd.game.rpc.match.MatchCancelRequest;
import com.zyd.game.rpc.match.MatchJoinCodec;
import com.zyd.game.rpc.match.MatchJoinReply;
import com.zyd.game.rpc.match.MatchJoinRequest;

/**
 * <b>{@code ddz-match} 的一个逻辑战区单元</b>：把 {@code match.join} / {@code match.cancel}
 * 落到 Redis ZSET 队列并用 {@link Matchmaker} 裁决。
 *
 * <p><b>为什么 join 既入队又立刻快照</b>：入队之后这个桶可能已经够人（新来的人刚好凑齐）。
 * 只在「定时扫描」里裁决会让最后一人的等待多一个扫描周期；入队即裁决把常见路径的延迟压到一次
 * ZRANGE。定时扫描（后续）只是兜底「有人取消后剩下的还能凑」这类情况。
 *
 * <p><b>结果码</b>：成功都是 {@code OK}。凑齐时 {@code MatchJoinReply.accepted=true}
 * 且 {@code position=0}（已入桌，不再排队）；没凑齐时 {@code position} 是它在队列里的排名（从 1 开始）。
 *
 * <p><b>为什么不在这里推送 {@code MatchResultNotify}</b>：房间分配属于 P2 的跨服房间单元；
 * P1 的匹配器只给「谁凑成一桌」这个裁决，回执里带成员，游戏服据此建房间并推送。
 *
 * <p><b>并发</b>：同一组的请求由宿主投到组级 Actor 串行执行，所以「快照 + 移除」之间不会与本组的
 * 另一次裁决交叉。多匹配器部署前需要把「ZRANGE + ZREM」改成 Lua 原子脚本（P5）。
 */
final class DdzMatchUnit implements WarZoneUnit {

    /** 队列没接上（部署没给 Redis）：拒绝而不是假装入队。 */
    static final String REASON_STORE_UNAVAILABLE = "MATCH_STORE_UNAVAILABLE";

    /** 入队参数非法（房型空 / 用户 id 非正）。 */
    static final String REASON_INVALID = "INVALID_ARGUMENT";

    /** 一次快照最多取多少候选（防止单个桶过大）。 */
    static final int SNAPSHOT_LIMIT = 64;

    private static final MatchJoinCodec JOIN_CODEC = new MatchJoinCodec();

    private static final MatchCancelCodec CANCEL_CODEC = new MatchCancelCodec();

    private final MatchQueueStore store;

    private final int seats;

    DdzMatchUnit(MatchQueueStore store, int seats) {
        this.store = store;
        this.seats = seats;
    }

    @Override
    public void onLoad() {
    }

    @Override
    public void onDraining() {
    }

    @Override
    public void onFlushBeforeHandoff() {
        // 队列在 Redis：没有本机内存态要刷。已入队的意图仍在共享队列里，新主接着裁决。
    }

    @Override
    public void onUnload() {
    }

    @Override
    public byte[] handle(String operation, byte[] payload) {
        if (MatchCalls.OPERATION_JOIN.equals(operation)) {
            MatchJoinRequest request = (MatchJoinRequest) JOIN_CODEC.decodeRequest(payload)[0];
            return JOIN_CODEC.encodeReply(join(request));
        }
        if (MatchCalls.OPERATION_CANCEL.equals(operation)) {
            MatchCancelRequest request = (MatchCancelRequest) CANCEL_CODEC.decodeRequest(payload)[0];
            return CANCEL_CODEC.encodeReply(cancel(request));
        }
        throw new IllegalArgumentException("ddz-match 不支持操作：" + operation);
    }

    /** 入队并尝试裁决。 */
    MatchJoinReply join(MatchJoinRequest request) {
        if (store == null) {
            return new MatchJoinReply(false, 0, REASON_STORE_UNAVAILABLE);
        }
        if (request.userId() <= 0 || request.roomType() == null || request.roomType().isBlank()) {
            return new MatchJoinReply(false, 0, REASON_INVALID);
        }
        store.enqueue(new RequestIntent(request));
        int bucket = RedisMatchQueueStore.bucket(request.rating());
        List<StoredMatchIntent> candidates = store.snapshot(request.roomType(), bucket, SNAPSHOT_LIMIT);
        List<StoredMatchIntent> table = Matchmaker.pickTable(candidates, request.roomType(), seats);
        if (table.size() == seats) {
            // 凑齐：移除这一桌，回执 accepted=true、position=0（已入桌）。
            store.removeAll(request.roomType(), bucket, table.stream().map(MatchIntent::userId).toList());
            return new MatchJoinReply(true, 0, "OK");
        }
        return new MatchJoinReply(true, positionOf(candidates, request.userId()), "OK");
    }

    /** 取消匹配（幂等）：不在队列里也回成功。 */
    MatchCancelReply cancel(MatchCancelRequest request) {
        if (store == null) {
            return new MatchCancelReply(false, REASON_STORE_UNAVAILABLE);
        }
        store.cancel(request.roomType(), request.ratingBucket(), request.userId());
        return new MatchCancelReply(true, "OK");
    }

    /** 排名（从 1 起）；快照按入队时间升序，找不到返回 0。 */
    private static int positionOf(List<StoredMatchIntent> candidates, long userId) {
        for (int i = 0; i < candidates.size(); i++) {
            if (candidates.get(i).userId() == userId) {
                return i + 1;
            }
        }
        return 0;
    }

    /** RPC 请求 → 队列意图（只在本单元内使用，字段与请求一一对应）。 */
    private record RequestIntent(MatchJoinRequest request) implements MatchIntent {
        @Override
        public long userId() {
            return request.userId();
        }

        @Override
        public int zoneId() {
            return request.zoneId();
        }

        @Override
        public String roomType() {
            return request.roomType();
        }

        @Override
        public int rating() {
            return request.rating();
        }

        @Override
        public long enqueuedAtMs() {
            return request.enqueuedAtMs();
        }
    }
}
