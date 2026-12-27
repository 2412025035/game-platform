package com.zyd.game.gm.crossserver;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 跨服匹配队列只读查询配置（{@code gm.crossserver}）。
 *
 * <p><b>默认关闭</b>：{@code enabled=false}（或不写整个块）时接口不注册，访问得到 404。
 * 开启后必须给 Redis 地址：缺 {@code host} 或端口越界在启动期失败（见 {@code GmCrossServerConfig}）。
 *
 * <p><b>只读口径</b>：GM 只做 {@code SCAN} / {@code ZRANGE} / {@code ZCARD} 这些只读命令，
 * 不提供任何改队列能力（强制解散 / 踢出队列不在只读范围，见跨服匹配规划 §11.2 A6-3）。
 *
 * @param enabled    是否启用（默认 false）
 * @param redis      匹配队列所在 Redis（与跨服 {@code matchQueue.redis.*} 同一个实例 / 逻辑库）
 * @param maxQueues  一次列表最多扫出多少个队列键（默认 200，范围 1..1000）
 * @param maxEntries 单个队列详情最多返回多少条成员（默认 100，范围 1..500）
 */
@ConfigurationProperties("gm.crossserver")
public record GmCrossServerProperties(boolean enabled, Redis redis, int maxQueues, int maxEntries) {

    /** 默认一次最多列出的队列键数。 */
    public static final int DEFAULT_MAX_QUEUES = 200;

    /** 默认单个队列最多返回的成员条数。 */
    public static final int DEFAULT_MAX_ENTRIES = 100;

    /** 上限：防止用超大 limit 把全部队列成员一次性拉回管理端。 */
    public static final int MAX_QUEUES_LIMIT = 1_000;

    public static final int MAX_ENTRIES_LIMIT = 500;

    /**
     * 匹配队列 Redis 地址。
     *
     * @param host 主机名或 IP（启用时不能为空）
     * @param port 端口（1..65535）
     * @param db   逻辑库编号（默认 0）
     */
    public record Redis(String host, int port, int db) {
    }

    public GmCrossServerProperties {
        maxQueues = maxQueues <= 0 ? DEFAULT_MAX_QUEUES : Math.min(maxQueues, MAX_QUEUES_LIMIT);
        maxEntries = maxEntries <= 0 ? DEFAULT_MAX_ENTRIES : Math.min(maxEntries, MAX_ENTRIES_LIMIT);
    }
}
