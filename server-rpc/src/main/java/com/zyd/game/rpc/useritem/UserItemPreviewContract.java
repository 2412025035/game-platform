package com.zyd.game.rpc.useritem;

import com.zyd.game.rpc.peer.contract.PeerContract;

/** 用户物品发放预览：只读演算，不执行、不入队资产命令。 */
@PeerContract("user.item")
public interface UserItemPreviewContract {

    ItemPreviewReply preview(ItemPreviewRequest request);
}
