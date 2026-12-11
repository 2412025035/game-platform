package com.zyd.game.misc.zone;

/**
 * <b>玩家 id 的十进制区号编码</b>：{@code userId = originZoneId * 10_000_000 + seq}。
 *
 * <h2>为什么在公共层</h2>
 * 这条规则有<b>两个消费者</b>：游戏服要用它决定「这个玩家落哪个分片」，
 * GM 要用它决定「这个操作员能不能管这个玩家」。两处各写一份的后果是漂移 ——
 * 而漂移的表现是「游戏服认为 7 服，GM 认为 70 服」，越权校验静默放行。
 * 所以实现放在 {@code misc}（游戏服、跨服、GM 都依赖它），游戏服侧
 * {@code com.zyd.game.gameserver.zone.config.ZoneUserIdCodec} 只做委托。
 *
 * <p><b>为什么是十进制前缀，而不是哈希分片</b>：
 * <ul>
 *   <li><b>人眼可读</b>：7 服第 123 号玩家是 {@code 70000123}，客服看一眼 id 就知道他在哪个区；</li>
 *   <li><b>O(1) 反解</b>：{@code originZoneId = userId / 10_000_000}，不需要查表、不需要缓存；</li>
 *   <li><b>合服零迁移</b>：玩家永远落 {@code user_z<originZoneId>}，合服只改「哪个单元管这个区」，
 *       不动 id、不动表。</li>
 * </ul>
 *
 * <p><b>容量</b>：每区 {@code 9_999_999} 个号（{@link #MAX_SEQ_PER_ZONE}）。区号上限
 * {@link #MAX_ZONE_ID} = 900 000 000，使 {@code encode} 的最大值约 {@code 9.0e15}，
 * 小于 JS 安全整数上限 {@code 2^53 - 1 ≈ 9.007e15} —— 客户端用 {@code number} 接 id 不会丢精度。
 *
 * <p><b>溢出绝不静默进位</b>：{@code seq} 超过 {@link #MAX_SEQ_PER_ZONE} 时<b>抛异常</b>。
 * 若图省事直接 {@code originZoneId * STRIDE + seq}，一个用满的区会把号发到下一个区的号段里，
 * 表现是「两个区的玩家 id 混在一起」，而且没有任何日志。
 *
 * <p><b>并发</b>：纯静态工具、无状态。
 */
public final class ZoneUserIdCodec {

    /** 每个区号的号段步长：{@code userId / ZONE_STRIDE} 即原始区号。 */
    public static final long ZONE_STRIDE = 10_000_000L;

    /** 单区最多能发的序号（{@code seq} 从 1 开始，所以可用号数是本值）。 */
    public static final long MAX_SEQ_PER_ZONE = ZONE_STRIDE - 1;

    /**
     * 允许的最大原始区号。
     *
     * <p>取 9 亿的理由：{@code 900_000_000 * 10_000_000 + 9_999_999 ≈ 9.00000001e15}，
     * 仍小于 JS 安全整数上限；再大就会让客户端 {@code Number} 丢精度（现象是「同一个 id 传回来变成别的数」）。
     */
    public static final int MAX_ZONE_ID = 900_000_000;

    private ZoneUserIdCodec() {
    }

    /**
     * 把「原始区号 + 区内序号」编码成玩家 id。
     *
     * @param originZoneId 原始区号（玩家注册时的区服，合服后不变）
     * @param seq          区内序号，从 1 开始
     * @return 玩家 id
     * @throws IllegalArgumentException 区号或序号越界（<b>绝不进位到下一个区号</b>）
     */
    public static long encode(int originZoneId, long seq) {
        if (originZoneId < 1 || originZoneId > MAX_ZONE_ID) {
            throw new IllegalArgumentException("<ZoneUserIdCodec> 原始区号越界：originZoneId=" + originZoneId
                    + "，允许范围 1~" + MAX_ZONE_ID);
        }
        if (seq < 1 || seq > MAX_SEQ_PER_ZONE) {
            throw new IllegalArgumentException("<ZoneUserIdCodec> 区内序号越界：originZoneId=" + originZoneId
                    + " seq=" + seq + "，允许范围 1~" + MAX_SEQ_PER_ZONE
                    + "。越界时绝不进位到下一个区号 —— 那会让两个区的玩家 id 混在一起");
        }
        return originZoneId * ZONE_STRIDE + seq;
    }

    /**
     * 反解原始区号。
     *
     * @param userId 玩家 id
     * @return 原始区号
     * @throws IllegalArgumentException id 非法（非正、余数为 0 表示「序号 0」、或区号超出上限）
     */
    public static int originZoneIdOf(long userId) {
        if (userId <= ZONE_STRIDE) {
            throw new IllegalArgumentException("<ZoneUserIdCodec> 玩家 id 太小，不是合法编码：userId=" + userId
                    + "（最小合法值 " + (ZONE_STRIDE + 1) + "）");
        }
        long seq = userId % ZONE_STRIDE;
        if (seq < 1) {
            throw new IllegalArgumentException("<ZoneUserIdCodec> 玩家 id 的区内序号为 0，不是合法编码：userId="
                    + userId);
        }
        long zoneId = userId / ZONE_STRIDE;
        if (zoneId > MAX_ZONE_ID) {
            throw new IllegalArgumentException("<ZoneUserIdCodec> 玩家 id 的区号超出上限：userId=" + userId
                    + " originZoneId=" + zoneId + "，上限 " + MAX_ZONE_ID);
        }
        return (int) zoneId;
    }

    /**
     * 反解区内序号。
     *
     * @param userId 玩家 id
     * @return 序号（从 1 开始）
     * @throws IllegalArgumentException id 非法（口径同 {@link #originZoneIdOf(long)}）
     */
    public static long seqOf(long userId) {
        originZoneIdOf(userId);
        return userId % ZONE_STRIDE;
    }

    /** 该区号下「最小的合法玩家 id」（{@code seq = 1}）。 */
    public static long minUserIdOf(int originZoneId) {
        return encode(originZoneId, 1);
    }
}