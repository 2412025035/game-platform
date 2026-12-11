package com.zyd.game.rpc.account;

import com.zyd.game.rpc.peer.contract.PeerContract;

/**
 * <b>账号解析契约</b>：{@code account.resolveOrCreate}。
 *
 * <p>服务端实现在账号的所有者（游戏服 / 平台服务端）；调用方是登录网关。
 *
 * <p><b>幂等是语义的一部分</b>：同一 {@code (platform, thirdAccount)} 重复调用必须返回同一个
 * {@code accountId}，只有第一次 {@code created=true}。登录重试、网关重启都不该造出第二个账号。
 *
 * <p><b>失败语义</b>：库不可用要<b>抛异常</b>（框架折成 {@code FAILED}），<b>不要</b>返回一个
 * 新 accountId 假装成功 —— 那会让同一个玩家每次登录都换一个账号。
 *
 * <p><b>并发</b>：实现会被并发调用，必须线程安全；唯一性由存储（唯一索引）保证，而不是靠内存判重。
 */
@PeerContract("account")
public interface AccountContract {

    /**
     * 解析或创建账号。
     *
     * @param request 已认证的第三方账号身份
     * @return 账号 id 与是否新建
     */
    AccountResolveReply resolveOrCreate(AccountResolveRequest request);
}
