package com.zyd.game.crossserver.match;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.LongSupplier;

import com.zyd.game.crossserver.CrossServerMetrics;
import com.zyd.game.crossserver.GameServerGateway;
import com.zyd.game.crossserver.WarZoneUnit;
import com.zyd.game.misc.match.MatchIntent;
import com.zyd.game.misc.match.MatchQueueStore;
import com.zyd.game.misc.match.Matchmaker;
import com.zyd.game.misc.match.RedisMatchQueueStore;
import com.zyd.game.misc.match.StoredMatchIntent;
import com.zyd.game.rpc.match.MatchCalls;
import com.zyd.game.rpc.match.CrossResultCodes;
import com.zyd.game.rpc.match.MatchCancelCodec;
import com.zyd.game.rpc.match.MatchCancelReply;
import com.zyd.game.rpc.match.MatchCancelRequest;
import com.zyd.game.rpc.match.MatchFoundCodec;
import com.zyd.game.rpc.match.MatchFoundNotice;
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
 * <p><b>凑齐之后怎么通知每个玩家</b>：本单元把桌成员（含各自 zoneId）与 {@code matchId} 编成
 * {@link MatchFoundNotice}，经通道 C 逐个推到成员所属游戏服（{@code match.found}）。游戏服随后
 * 以 {@code matchId} 幂等调用 {@code room.create} 拿到房号，再给本地玩家推 {@code 2_103}。
 * 房号由 {@code ddz-room} 分配，所以这里不能直接推 {@code 2_103}。
 *
 * <p><b>按组过滤 + 按组隔离队列</b>：队列键按 {@code scope}（{@code g<groupIndex>}）隔离，
 * 多个组互不占用快照窗口；{@code groupZones} 过滤保留作防御（单测直接构造时 {@code scope} 为空、
 * 只靠它过滤）。保证同桌玩家的 {@code room.enter} 路由到同一分组。
 *
 * <p><b>多匹配器竞争（A6-1）</b>：队列读后写改为 {@link MatchQueueStore#claim} 原子领取
 * （Redis Lua：成员全部存在才一起删）。两个裁决者选中同一桌时只有一个成功并 fanout，
 * 输家最多重试 {@value #CLAIM_ATTEMPTS} 次（重取快照）；若自己已被胜者这一桌带走则按已入桌回，
 * 不重新入队，避免同一玩家被发两次 {@code match.found}。
 *
 * <p><b>并发</b>：同一组的请求由宿主投到组级 Actor 串行执行；即便脱离该前提（或多节点竞争），
 * 裁决正确性由原子 {@code claim} 保证。
 */
final class DdzMatchUnit implements WarZoneUnit {

    /** 队列没接上（部署没给 Redis）：拒绝而不是假装入队。 */
    static final String REASON_STORE_UNAVAILABLE = CrossResultCodes.MATCH_STORE_UNAVAILABLE;

    /** 入队参数非法（房型空 / 用户 id 非正）。 */
    static final String REASON_INVALID = CrossResultCodes.INVALID_ARGUMENT;

    /** 一次快照最多取多少候选（防止单个桶过大）。 */
    static final int SNAPSHOT_LIMIT = 64;

    /** 原子领取失败后的最大重试次数（每次重取快照重新选桌）。 */
    static final int CLAIM_ATTEMPTS = 3;

    /** 不接指标 / 日志的默认实现。 */
    private static final CrossServerMetrics NOOP_METRICS = new CrossServerMetrics(null, null);

    private static final MatchJoinCodec JOIN_CODEC = new MatchJoinCodec();

    private static final MatchCancelCodec CANCEL_CODEC = new MatchCancelCodec();

    private static final MatchFoundCodec FOUND_CODEC = new MatchFoundCodec();

    private final MatchQueueStore store;

    private final int seats;

    /** 本组包含的区服；空 = 不过滤（单测 / 未装配组信息）。 */
    private final List<Integer> groupZones;

    /** 队列作用域（{@code g<groupIndex>}）；空串 = 不分组（单测 / 旧口径）。 */
    private final String scope;

    /** 通道 C 回源网关；{@code null} = 不广播（单测裁决逻辑时用）。 */
    private final GameServerGateway gateway;

    private final CrossServerMetrics metrics;

    private final LongSupplier clock;

    /** 单测直接构造：不过滤组、不广播、不分组、不记指标。 */
    DdzMatchUnit(MatchQueueStore store, int seats) {
        this(store, seats, List.of(), null, "", null, System::currentTimeMillis);
    }

    /** 单测直接构造（带组过滤 / 网关）。 */
    DdzMatchUnit(MatchQueueStore store, int seats, List<Integer> groupZones, GameServerGateway gateway) {
        this(store, seats, groupZones, gateway, "", null, System::currentTimeMillis);
    }

    /** 单测直接构造（带指标）。 */
    DdzMatchUnit(MatchQueueStore store, int seats, List<Integer> groupZones, GameServerGateway gateway,
                 String scope, CrossServerMetrics metrics) {
        this(store, seats, groupZones, gateway, scope, metrics, System::currentTimeMillis);
    }

    DdzMatchUnit(MatchQueueStore store, int seats, List<Integer> groupZones, GameServerGateway gateway,
                 String scope, CrossServerMetrics metrics, LongSupplier clock) {
        this.store = store;
        this.seats = seats;
        this.groupZones = groupZones == null ? List.of() : List.copyOf(groupZones);
        this.gateway = gateway;
        this.scope = scope == null ? "" : scope;
        this.metrics = metrics == null ? NOOP_METRICS : metrics;
        this.clock = clock == null ? System::currentTimeMillis : clock;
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

    /** 入队并尝试裁决（原子领取；冲突时重取快照重试）。 */
    MatchJoinReply join(MatchJoinRequest request) {
        if (store == null) {
            metrics.matchJoined("rejected");
            return new MatchJoinReply(false, 0, REASON_STORE_UNAVAILABLE);
        }
        if (request.userId() <= 0 || request.roomType() == null || request.roomType().isBlank()) {
            metrics.matchJoined("rejected");
            return new MatchJoinReply(false, 0, REASON_INVALID);
        }
        store.enqueue(scope, new RequestIntent(request));
        String roomType = request.roomType();
        int bucket = RedisMatchQueueStore.bucket(request.rating());
        for (int attempt = 0; attempt < CLAIM_ATTEMPTS; attempt++) {
            List<StoredMatchIntent> all = store.snapshot(scope, roomType, bucket, SNAPSHOT_LIMIT);
            List<StoredMatchIntent> candidates = inSameGroup(all);
            List<StoredMatchIntent> table = Matchmaker.pickTable(candidates, roomType, seats);
            if (table.size() == seats) {
                if (store.claim(scope, roomType, bucket, table)) {
                    announceTable(roomType, table);
                    metrics.matchTable();
                    metrics.matchJoined("matched");
                    long now = clock.getAsLong();
                    for (StoredMatchIntent member : table) {
                        metrics.matchWait(roomType, now - member.enqueuedAtMs());
                    }
                    return new MatchJoinReply(true, 0, CrossResultCodes.OK);
                }
                // 被别的裁决者抢先领走了一部分成员：重取快照再试，不在这里重复入队。
                metrics.matchClaimConflict();
                continue;
            }
            int position = positionOf(candidates, request.userId());
            if (position == 0) {
                position = positionOf(all, request.userId());
            }
            // 不在队列里（position=0）说明刚被别的胜者那桌带走：按已入桌计，不再重复入队。
            metrics.matchJoined(position == 0 ? "matched" : "queued");
            return new MatchJoinReply(true, position, CrossResultCodes.OK);
        }
        // 重试用尽：再快照一次决定自己是「已被胜者那桌带走」还是仍在排队。
        List<StoredMatchIntent> all = store.snapshot(scope, roomType, bucket, SNAPSHOT_LIMIT);
        int position = positionOf(all, request.userId());
        if (position == 0) {
            // 不在队列里：极大概率刚被胜出的 claim 带走（对方已向本玩家 fanout match.found），按已入桌回。
            metrics.matchJoined("matched");
            return new MatchJoinReply(true, 0, CrossResultCodes.OK);
        }
        metrics.matchJoined("queued");
        return new MatchJoinReply(true, position, CrossResultCodes.OK);
    }

    /** 取消匹配（幂等）：不在队列里也回成功。 */
    MatchCancelReply cancel(MatchCancelRequest request) {
        if (store == null) {
            metrics.matchCancelled("rejected");
            return new MatchCancelReply(false, REASON_STORE_UNAVAILABLE);
        }
        store.cancel(scope, request.roomType(), request.ratingBucket(), request.userId());
        metrics.matchCancelled("cancelled");
        return new MatchCancelReply(true, CrossResultCodes.OK);
    }

    /** 凑齐一桌后向每个成员的游戏服推 {@code match.found}（无网关时只做裁决，单测用）。 */
    private void announceTable(String roomType, List<StoredMatchIntent> table) {
        if (gateway == null) {
            return;
        }
        String matchId = "m-" + UUID.randomUUID();
        List<MatchFoundNotice.Member> members = table.stream()
                .sorted(Comparator.comparingLong(MatchIntent::userId))
                .map(intent -> new MatchFoundNotice.Member(intent.userId(), intent.zoneId()))
                .toList();
        byte[] payload = FOUND_CODEC.encode(new MatchFoundNotice(matchId, roomType,
                MatchCalls.LINK_MODE_GATEWAY, members));
        for (MatchFoundNotice.Member member : members) {
            try {
                gateway.notify(member.zoneId(), member.userId(), MatchCalls.MATCH_FOUND_EVENT, payload);
            } catch (RuntimeException e) {
                // 通道 C 是可丢通知：一个成员推送失败不重开这一桌，重连后客户端可重新匹配。
                metrics.matchFanoutFailed();
            }
        }
    }

    /** 只保留本组成员区服的候选（不再额外分配，过滤结果直接用于裁决与排名）。 */
    private List<StoredMatchIntent> inSameGroup(List<StoredMatchIntent> candidates) {
        if (groupZones.isEmpty()) {
            return candidates;
        }
        List<StoredMatchIntent> filtered = new ArrayList<>(candidates.size());
        for (StoredMatchIntent candidate : candidates) {
            if (groupZones.contains(candidate.zoneId())) {
                filtered.add(candidate);
            }
        }
        return filtered;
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
