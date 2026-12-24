package com.zyd.game.crossserver.ticket;

import java.util.Objects;
import java.util.Optional;

import com.zyd.game.redis.RedisNode;

/**
 * <b>一次性房间票据的签发与消费</b>（路径 B，P4）。
 *
 * <h2>为什么是「签发 → 消费 → 重放被拒」这三步</h2>
 * 跨服入口不认识玩家会话；游戏服认识会话，于是先签发一张绑定
 * {@code (userId, roomId, leaseEpoch, expireAtMs, nonce, ratingDigest)} 的票，
 * 把它交给客户端或经回源通道带给跨服。跨服入口拿票到 Redis 里用 {@link RedisNode#getDel(String)}
 * <b>原子取走并删除</b>：同一张票无论被重放多少次、甚至两个消费线程同时读到，
 * 只有一个能拿到值，其余全部 {@link TicketRejectReason#REPLAYED}。
 *
 * <h2>双重过期防线</h2>
 * Redis TTL（秒，向上取整，至少 1 秒）负责自动回收键；票据里的 {@code expireAtMs}
 * 负责精确判定毫秒级过期。只靠 TTL 会把「TTL 已过但键尚未被惰性删除」当成有效票，
 * 只靠业务时间则会在 Redis 里留垃圾键。
 *
 * <h2>为什么没有签名</h2>
 * 票据存于受控 Redis、由游戏服签发且只经回源通道传递，nonce 不可预测；
 * 路径 B 的网关认证属于后续独立规划（见跨服匹配规划 P4「不实现网关」）。
 * 若将来票据要经不可信客户端长时间持有，必须补 MAC 签名，不能沿用本版假设。
 *
 * <p><b>并发</b>：无状态；同一票据的一次性由 Redis 的 GETDEL 原子性保证。
 */
public final class RoomTicketStore {

    /** 签发成功的结论：票据 + 建议 TTL（秒）。 */
    public record Issued(RoomTicket ticket, int ttlSeconds) {
    }

    /** 消费结果：成功给出票据，失败给出机器可读原因。 */
    public record Consumption(RoomTicket ticket, TicketRejectReason rejectReason) {
        public Consumption {
            if ((ticket == null) == (rejectReason == null)) {
                throw new IllegalArgumentException("成功必须带票、失败必须带原因，二者恰好一个");
            }
        }

        public static Consumption ok(RoomTicket ticket) {
            return new Consumption(ticket, null);
        }

        public static Consumption rejected(TicketRejectReason reason) {
            return new Consumption(null, reason);
        }

        public boolean accepted() {
            return ticket != null;
        }
    }

    private final RedisNode redis;

    private final java.util.function.LongSupplier clockMillis;

    private final java.util.function.Supplier<String> nonces;

    public RoomTicketStore(RedisNode redis) {
        this(redis, System::currentTimeMillis, RoomTicketStore::randomNonce);
    }

    /** 用例入口：注入时钟与 nonce 生成器，保证可复现。 */
    public RoomTicketStore(RedisNode redis, java.util.function.LongSupplier clockMillis,
                           java.util.function.Supplier<String> nonces) {
        this.redis = Objects.requireNonNull(redis, "redis");
        this.clockMillis = Objects.requireNonNull(clockMillis, "clockMillis");
        this.nonces = Objects.requireNonNull(nonces, "nonces");
    }

    /**
     * 签发一张一次性票。
     *
     * @param userId       玩家 id（必须为正）
     * @param roomId       房号
     * @param leaseEpoch   房间租约代次
     * @param ttlSeconds   有效期（秒，必须为正）
     * @param ratingDigest 匹配评分摘要（可空）
     * @return 票据与 TTL
     */
    public Issued issue(long userId, String roomId, long leaseEpoch, int ttlSeconds, String ratingDigest) {
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("票据 TTL 必须为正（秒）：" + ttlSeconds);
        }
        long now = clockMillis.getAsLong();
        RoomTicket ticket = new RoomTicket(userId, roomId, leaseEpoch, now + ttlSeconds * 1000L,
                nonces.get(), ratingDigest);
        redis.setex(ticket.key(), java.util.Base64.getEncoder().encodeToString(ticket.encode()), ttlSeconds);
        return new Issued(ticket, ttlSeconds);
    }

    /** 签发一张一次性票（显式指定 nonce；用于测试或调用方自带唯一串）。 */
    public Issued issueWithNonce(long userId, String roomId, long leaseEpoch, int ttlSeconds,
                                 String ratingDigest, String nonce) {
        if (ttlSeconds <= 0) {
            throw new IllegalArgumentException("票据 TTL 必须为正（秒）：" + ttlSeconds);
        }
        long now = clockMillis.getAsLong();
        RoomTicket ticket = new RoomTicket(userId, roomId, leaseEpoch, now + ttlSeconds * 1000L,
                nonce, ratingDigest);
        redis.setex(ticket.key(), java.util.Base64.getEncoder().encodeToString(ticket.encode()), ttlSeconds);
        return new Issued(ticket, ttlSeconds);
    }

    /**
     * 消费一张票（原子 GETDEL）。
     *
     * @param nonce 票据里的 nonce（决定 Redis 键）
     * @return 成功 = 票据；失败 = {@code REPLAYED} / {@code EXPIRED} / {@code BAD_TICKET} / {@code UNAVAILABLE}
     */
    public Consumption consume(String nonce) {
        if (nonce == null || nonce.isBlank()) {
            return Consumption.rejected(TicketRejectReason.BAD_TICKET);
        }
        String raw;
        try {
            raw = redis.getDel(com.zyd.game.misc.key.RoomTicketKeys.key(nonce));
        } catch (RuntimeException e) {
            // Redis 不可达：绝不能当成「已被消费」或「票据无效」——那会让路径 B 静默失败。
            return Consumption.rejected(TicketRejectReason.UNAVAILABLE);
        }
        if (raw == null) {
            return Consumption.rejected(TicketRejectReason.REPLAYED);
        }
        RoomTicket ticket;
        try {
            ticket = RoomTicket.decode(java.util.Base64.getDecoder().decode(raw));
        } catch (RuntimeException e) {
            return Consumption.rejected(TicketRejectReason.BAD_TICKET);
        }
        if (!nonce.equals(ticket.nonce())) {
            // 键与内容不一致：说明该键被别的数据污染，或有人伪造了值。
            return Consumption.rejected(TicketRejectReason.BAD_TICKET);
        }
        if (clockMillis.getAsLong() >= ticket.expireAtMs()) {
            return Consumption.rejected(TicketRejectReason.EXPIRED);
        }
        return Consumption.ok(ticket);
    }

    /** 主动作废一张尚未消费的票（例如房间被提前解散）。 */
    public void revoke(String nonce) {
        if (nonce != null && !nonce.isBlank()) {
            redis.del(com.zyd.game.misc.key.RoomTicketKeys.key(nonce));
        }
    }

    private static String randomNonce() {
        byte[] bytes = new byte[16];
        new java.security.SecureRandom().nextBytes(bytes);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 供调用方核对「这张票是不是给我这个房间/玩家签的」（不决定是否一次性）。 */
    public static boolean matches(RoomTicket ticket, long userId, String roomId, long leaseEpoch) {
        return ticket != null && ticket.userId() == userId && ticket.roomId().equals(roomId)
                && ticket.leaseEpoch() == leaseEpoch;
    }
}
