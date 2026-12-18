package com.zyd.game.gameserver.zone.config;

/**
 * <b>玩家 id 的十进制区号编码</b>：{@code userId = originZoneId * 10_000_000 + seq}。
 *
 * <h2>本类是委托，实现不在这里</h2>
 * 规则的唯一实现在 {@code com.zyd.game.misc.zone.ZoneUserIdCodec}（2026-12-11 下沉）。
 * 原因：GM 也要用同一条规则做「按区服细分」的授权判断（见 {@code GmItemScopePolicy}），
 * 而 GM 不允许依赖 mainserver（见 {@code docs/plans/todo/platform-refactor-plan-13-gm-and-item.md} §13.1）。
 * 两处各写一份的后果是漂移，漂移的表现是「游戏服认为 7 服、GM 认为 70 服」，越权校验静默放行。
 *
 * <p><b>为什么保留这个同名类而不是改掉全部调用点</b>：它在 mainserver 与 ops-toolkit 里有
 * 一百多处引用（分片路由、号段生成、运维 SQL 工具）。委托层让这些调用点一个字都不用改，
 * 同时保证只有一份逻辑。<b>不要在这里重新抄一遍算法</b> —— 那正是本类要消除的东西。
 *
 * <p><b>为什么是十进制前缀，而不是哈希分片</b>：
 * <ul>
 *   <li><b>人眼可读</b>：7 服第 123 号玩家是 {@code 70000123}，客服看一眼 id 就知道他在哪个区；</li>
 *   <li><b>O(1) 反解</b>：{@code originZoneId = userId / 10_000_000}，不需要查表、不需要缓存；</li>
 *   <li><b>合服零迁移</b>：玩家永远落 {@code user_z<originZoneId>}，合服只改「哪个单元管这个区」，
 *       不动 id、不动表。</li>
 * </ul>
 *
 * <p><b>溢出绝不静默进位</b>：{@code seq} 超过 {@link #MAX_SEQ_PER_ZONE} 时<b>抛异常</b>。
 * 若图省事直接 {@code originZoneId * STRIDE + seq}，一个用满的区会把号发到下一个区的号段里，
 * 表现是「两个区的玩家 id 混在一起」，而且没有任何日志。
 *
 * <p><b>并发</b>：纯静态工具、无状态。
 */
public final class ZoneUserIdCodec {

    /** 每个区号的号段步长：{@code userId / ZONE_STRIDE} 即原始区号。 */
    public static final long ZONE_STRIDE = com.zyd.game.misc.zone.ZoneUserIdCodec.ZONE_STRIDE;

    /** 单区最多能发的序号（{@code seq} 从 1 开始，所以可用号数是本值）。 */
    public static final long MAX_SEQ_PER_ZONE = com.zyd.game.misc.zone.ZoneUserIdCodec.MAX_SEQ_PER_ZONE;

    /**
     * 允许的最大原始区号。
     *
     * <p>取 9 亿的理由：{@code 900_000_000 * 10_000_000 + 9_999_999 ≈ 9.00000001e15}，
     * 仍小于 JS 安全整数上限；再大就会让客户端 {@code Number} 丢精度（现象是「同一个 id 传回来变成别的数」）。
     */
    public static final int MAX_ZONE_ID = com.zyd.game.misc.zone.ZoneUserIdCodec.MAX_ZONE_ID;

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
        return com.zyd.game.misc.zone.ZoneUserIdCodec.encode(originZoneId, seq);
    }

    /**
     * 反解原始区号。
     *
     * @param userId 玩家 id
     * @return 原始区号
     * @throws IllegalArgumentException id 非法（非正、余数为 0 表示「序号 0」、或区号超出上限）
     */
    public static int originZoneIdOf(long userId) {
        return com.zyd.game.misc.zone.ZoneUserIdCodec.originZoneIdOf(userId);
    }

    /**
     * 反解区内序号。
     *
     * @param userId 玩家 id
     * @return 序号（从 1 开始）
     * @throws IllegalArgumentException id 非法（口径同 {@link #originZoneIdOf(long)}）
     */
    public static long seqOf(long userId) {
        return com.zyd.game.misc.zone.ZoneUserIdCodec.seqOf(userId);
    }

    /** 该区号下「最小的合法玩家 id」（{@code seq = 1}）。 */
    public static long minUserIdOf(int originZoneId) {
        return com.zyd.game.misc.zone.ZoneUserIdCodec.minUserIdOf(originZoneId);
    }
}