/**
 * <b>账号入站操作（跨进程）</b>：把「渠道身份 → 账号」与「实名核验」两条账号级能力
 * 暴露为对端可调用的 {@code account.*} 操作。
 *
 * <p><b>职责</b>：本包只有两个类，各登记一个入站操作（{@code PeerCallHandler}），
 * 由 {@code PeerService} 启动前 {@code register(expectedToken)} 注册：
 * <ul>
 *   <li>{@link com.zyd.game.gameserver.user.account.PeerAccountResolveOperation}
 *       （{@code account.resolveOrCreate}）：渠道身份 → 账号 id，必要时建账号行；</li>
 *   <li>{@link com.zyd.game.gameserver.user.account.PeerAuthIdCardOperation}
 *       （{@code account.authIdCard}）：实名核验并写入账号表。</li>
 * </ul>
 *
 * <p><b>为什么在账号表而不是用户表</b>：这两件事都发生在<b>选服之前</b>（还没有 userId）：
 * 解析账号要分配 {@code AccountId}，实名属于账号（{@code accountidcard} 的主键是
 * {@code AccountId}）。用户行在下一次登录时由 {@code UserData#updateIdCard} 从账号表同步。
 *
 * <p><b>依赖方向</b>：{@code rpc.account}（契约）+ {@code rpc.peer}（绑定 / 口令）+
 * {@code user} 根包的 {@code AccountDAO} / {@code ChannelDAO} + {@code user.idcard}
 * （格式校验 / 第三方核验）+ {@code config}。本包<b>不</b>反向进入 {@code user.login}
 * 或用户在线表 —— 它只碰账号级存储。
 *
 * <p><b>边界</b>：本包不做会话、不做登录、不做用户对象管理；它回答的只是
 * 「这个渠道身份对应哪个账号」与「这个账号的实名是否成立」。
 *
 * <p><b>并发</b>：无状态。账号唯一性由存储主键保证（渠道映射表 {@code (ChannelId, ThirdAccount)}），
 * <b>不</b>靠进程内锁 —— 多网关实例部署时必须成立。
 *
 * <p><b>失败语义</b>：参数非法回 {@code REJECTED/BAD_REQUEST}；库或核验服务异常折成失败码，
 * <b>绝不</b>在失败时返回一个新建的 id 或落进实名写入路径。
 */
package com.zyd.game.gameserver.user.account;
