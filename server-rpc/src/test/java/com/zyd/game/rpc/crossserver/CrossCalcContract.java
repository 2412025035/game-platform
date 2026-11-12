package com.zyd.game.rpc.crossserver;

import com.zyd.game.rpc.peer.contract.PeerContract;

/**
 * 用例契约：跨服进程的业务处理器<b>也</b>用接口定义协议。
 *
 * <p>它证明的是「同一份契约两侧通用」—— 调用方用 {@code PeerRemotes.remote}，
 * 服务端用 {@code CrossServerContracts.adapt} 接进路由，两边都不写操作名字符串。
 */
@PeerContract("test.cross")
public interface CrossCalcContract {

    int add(int left, int right);

    int boom();

    int rejected();
}
