package com.zyd.game.misc.key;

/**
 * <b>Redis 逻辑库名</b>：自有实现（2026-11-11）。
 *
 * <p>这六个字符串是<b>Redis key 的第一段</b>（{@code counter:...} / {@code rank:...}），
 * 改一个就意味着「线上已有的计数/排行读不到」—— 那是静默的数据分裂，不会报错。
 * 所以值必须与线上既有名字逐字节一致；形状由 {@code ConstsShapeTest} 固定住。
 */
public class RedisNames {

    public static final String CACHE = "cache";
    public static final String BATTLE = "battle";
    public static final String RANK = "rank";
    public static final String COUNTER = "counter";
    public static final String SESSION = "session";
    public static final String MAP = "map";
    /** 跨服匹配队列（2026-12-22 新增）：{@code match:<roomType>:<bucket>}。 */
    public static final String MATCH = "match";

    private RedisNames() {
    }
}
