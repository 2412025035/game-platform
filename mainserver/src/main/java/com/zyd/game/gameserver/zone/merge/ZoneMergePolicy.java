package com.zyd.game.gameserver.zone.merge;

/**
 * <b>一张服共有表在合服时的搬运规则</b>。
 *
 * <p><b>为什么是枚举而不是「每张表自己写一段合并代码」</b>：合服是一次性、高风险、低频的操作。
 * 每张表一段自由代码，意味着每次合服都要重新审一遍「这段代码会不会把数据写丢」；
 * 而枚举把规则收敛成 4 大类、8 种取值，审的就是「这张表归哪一类」这一件事。
 *
 * <p><b>四类语义</b>：
 * <ul>
 *   <li><b>独立实体</b>（{@link #COPY_BY_GLOBAL_ID} / {@link #COPY_WITH_UNIQUE_RENAME}）：
 *       主键全局唯一，直接搬；带服内唯一名约束的实体冲突时改名；</li>
 *   <li><b>单服键值</b>（{@link #MERGE_KV_KEEP_TARGET} / {@link #MERGE_KV_SUM} /
 *       {@link #MERGE_KV_MAX} / {@link #MERGE_KV_RESET}）：同一个键在两个单元各有一份，
 *       按规则合成一份；</li>
 *   <li><b>排他竞争</b>（{@link #SETTLE_AND_RESET}）：排行榜、城池归属、竞技场 ——
 *       合服前结算发奖，合并时清空或按分数重建；</li>
 *   <li><b>永久荣誉</b>（{@link #KEEP_ORIGINAL_ZONE}）：开服首杀、历史纪录 ——
 *       主键带 {@code original_zone_id}，原样并入并保留原区号标识。</li>
 * </ul>
 *
 * <p><b>并发</b>：枚举常量不可变。
 */
public enum ZoneMergePolicy {

    /**
     * 独立实体，主键全局唯一（应用侧发号生成）：合服时原样拷入目标库。
     *
     * <p>适用：公会、战队、拍卖行订单这类「id 本身就是全局唯一」的实体。
     */
    COPY_BY_GLOBAL_ID("独立实体：主键全局唯一，原样拷入目标库"),

    /**
     * 带<b>服内唯一名</b>约束的实体：冲突时自动加后缀（如 {@code .S<originZoneId>}）后拷入。
     *
     * <p>适用：公会名、战队名、排行榜称号这类「同一单元内不能重名」的实体。
     * <b>不能</b>直接改名到「截断 + 数字」——那会让两个不同的实体看起来像同一个。
     */
    COPY_WITH_UNIQUE_RENAME("带服内唯一名：冲突时加 .S<originZoneId> 后缀"),

    /**
     * 单服键值：目标已有则<b>保留目标</b>，源独有的键补进去。
     *
     * <p>适用：配置型/开关型状态 —— 目标单元的设置优先级更高。
     */
    MERGE_KV_KEEP_TARGET("单服键值：目标优先，源独有的键补入"),

    /**
     * 单服键值：同一个键的数值<b>相加</b>。
     *
     * <p>适用：全服累计计数（击杀数、捐献总额）。
     */
    MERGE_KV_SUM("单服键值：同键数值相加"),

    /**
     * 单服键值：同一个键取<b>较大值</b>。
     *
     * <p>适用：历史最高分、最高同时在线这类「只增不减」的纪录。
     */
    MERGE_KV_MAX("单服键值：同键取较大值"),

    /**
     * 单服键值：<b>清空</b>（源与目标的这份状态都不保留）。
     *
     * <p>适用：随赛季/周期重置的状态 —— 合并时刻恰好是新一轮的起点。
     */
    MERGE_KV_RESET("单服键值：合并时清空（新周期起点）"),

    /**
     * 排他竞争类：合服<b>前</b>结算发奖，合并时清空或按分数重建。
     *
     * <p>适用：排行榜、城池归属、竞技场名次。
     * <b>先结算再合并</b>是关键顺序：先合并会让两个单元的玩家按新规则重排，
     * 原本已经该发奖的名次被改写，而奖励已经按旧名次发过了。
     */
    SETTLE_AND_RESET("排他竞争：合并前结算发奖，合并时清空/重建"),

    /**
     * 永久荣誉：主键带 {@code original_zone_id}，源库条目<b>原样并入</b>并保留原区号标识。
     *
     * <p>适用：开服首杀、首个满级、历史纪录 —— 这些事实属于「当时那个服」，不能被合并抹掉。
     */
    KEEP_ORIGINAL_ZONE("永久荣誉：保留原区号，原样并入");

    private final String summary;

    ZoneMergePolicy(String summary) {
        this.summary = summary;
    }

    /** 给人看的一句话说明（合服预检报表直接打印它）。 */
    public String summary() {
        return summary;
    }

    /** 是否属于「单服键值」类（KV 聚合）。 */
    public boolean isKeyValueMerge() {
        return this == MERGE_KV_KEEP_TARGET || this == MERGE_KV_SUM
                || this == MERGE_KV_MAX || this == MERGE_KV_RESET;
    }

    @Override
    public String toString() {
        return name() + "(" + summary + ")";
    }
}
