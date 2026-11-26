package com.zyd.game.rpc.useritem;

/**
 * 快照查询请求。
 *
 * <p><b>为什么只有一个字段</b>：查询的语义是「这个用户的全部持有」。
 * 加「只要某类物品」「只要某几个定义」这类过滤会把「谁该过滤」推到服务端，
 * 而服务端的过滤只能靠 SQL，等于让调用方间接决定服务端怎么查。
 * 需要的过滤由调用方拿到快照后自己做 —— 一个用户的物品行是几十到几百条的量级。
 *
 * @param userId 目标用户；{@code <= 0} 视为非法（由服务端实现拒绝，不在线格式里判）
 */
public record ItemSnapshotRequest(long userId) {
}
