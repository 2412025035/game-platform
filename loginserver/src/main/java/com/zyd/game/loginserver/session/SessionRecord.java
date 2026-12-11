package com.zyd.game.loginserver.session;

import java.util.Objects;

/**
 * 一次已签发会话的<b>服务端事实</b>：token 代表的用户、来源与有效期。
 *
 * <p><b>为什么不把用户信息编码进 token</b>：token 只是索引，字段都在这里。
 * 于是「撤销」是删一条记录，而不是等一个不可撤销的密文过期。
 *
 * <p><b>IP 只记录不拒绝</b>：移动网络会换出口 IP，严格绑定会把正常玩家挡在门外；
 * 需要风控时按段校验，由调用方决定，不在本类型里。
 *
 * @param userId       用户 id
 * @param accountId    账号 id
 * @param ip           签发时的客户端 IP（仅记录，用于排查与风控）
 * @param zoneId       目标逻辑区服
 * @param createTimeMs 签发时刻（毫秒）
 */
public record SessionRecord(long userId, long accountId, String ip, int zoneId, long createTimeMs) {

    public SessionRecord {
        Objects.requireNonNull(ip, "ip");
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        if (zoneId <= 0) {
            throw new IllegalArgumentException("zoneId 必须为正：" + zoneId);
        }
    }
}
