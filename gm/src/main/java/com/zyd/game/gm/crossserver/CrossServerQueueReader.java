package com.zyd.game.gm.crossserver;

import java.util.List;

/**
 * 匹配队列的只读存储端口：GM 工作台只需要「有哪些队列、每个队列多少人、队里是谁」。
 *
 * <p>抽成接口让服务层可以在没有 Redis 的单测里用替身驱动（截断、脏成员、空队列等边界都能确定性验证）；
 * 生产实现见 {@link RedisCrossServerQueueReader}，只发 {@code SCAN} / {@code ZCARD} / {@code ZRANGE}。
 */
public interface CrossServerQueueReader {

    /** 扫描匹配队列键（{@code match:*}），最多 {@code limit} 个。 */
    List<String> scanQueueKeys(int limit);

    /** 队列当前长度（键不存在返回 0）。 */
    long queueSize(String key);

    /** 按入队顺序取前 {@code limit} 个原始成员字符串（可能含无法解析的脏数据）。 */
    List<String> members(String key, int limit);
}
