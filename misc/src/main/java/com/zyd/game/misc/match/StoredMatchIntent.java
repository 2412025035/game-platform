package com.zyd.game.misc.match;

/**
 * 队列里读回的匹配意图：member 只存了 userId，其余字段由存储层在编码时一并写入。
 *
 * <p>本接口让存储层与领域层解耦：Redis 实现可以把意图编码成紧凑字符串，
 * 再解回这个对象；测试替身可以直接用内存对象。
 */
public interface StoredMatchIntent extends MatchIntent {
}
