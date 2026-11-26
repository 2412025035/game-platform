package com.zyd.game.rpc.useritem;

import com.zyd.game.rpc.peer.contract.PeerContract;

/**
 * <b>用户物品查询契约</b>：{@code user.item.snapshot}。
 *
 * <p>服务端实现放在用户所有者（游戏服）；调用方目前是 GM。
 * 操作名由 {@code @PeerContract} 前缀 + 方法名推出，<b>不要手工拼字符串</b> ——
 * 拼错的后果是对端回 {@code UNSUPPORTED}，看起来像「没部署这条操作」。
 *
 * <p><b>失败语义</b>：读不到（库连不上、超时）要<b>抛异常</b>，由框架折成 {@code FAILED}，
 * 让调用方明确知道「这次没读到」；<b>不要</b>返回空快照 —— 空快照在业务上表示
 * 「这个用户没有物品行」，两者混淆的结果是 GM 把故障显示成空背包。
 *
 * <p><b>并发</b>：实现会被并发调用，必须线程安全。
 */
@PeerContract("user.item")
public interface UserItemContract {

    /**
     * 读某个用户的物品快照。
     *
     * @param request 目标用户
     * @return 快照；没有物品行时 {@code rows} 为空列表（<b>不代表</b>用户不存在）
     */
    ItemSnapshotReply snapshot(ItemSnapshotRequest request);
}
