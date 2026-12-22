package com.zyd.game.misc.match;

/**
 * <b>一条匹配意图</b>：进 Redis ZSET 的 member 内容由它编码，凑桌判定只读这几个字段。
 *
 * <p><b>为什么是接口而不是 record</b>：存储层可以只保留编码后的字符串（JSON / 定长分隔符），
 * 调用方则用自己的领域对象实现它。这样纯计算层不依赖任何序列化库。
 *
 * <p><b>userId 唯一</b>：同一玩家在队列里只能有一条意图；入队时以 userId 为 member 身份，
 * 重复入队必须覆盖旧意图（由存储层保证）。
 */
public interface MatchIntent {

    /** 玩家 id（队列成员身份）。 */
    long userId();

    /** 所属游戏服区服 id（回告结果的落点）。 */
    int zoneId();

    /** 房型 id（如 {@code doudizhu}）。 */
    String roomType();

    /** 匹配评分（斗地主初期可直接用 0 —— 等价于纯 FIFO）。 */
    int rating();

    /** 入队时间（毫秒，由调用方时钟提供；ZSET score 也用它）。 */
    long enqueuedAtMs();
}
