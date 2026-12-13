package com.zyd.game.rpc.account;

/**
 * 用户解析请求：{@code user.resolveOrCreate}。
 *
 * @param accountId     账号 id（由 {@code account.resolveOrCreate} 得到）
 * @param zoneId        目标区服（允许是已合服的老区号，重定向由状态所有者处理）
 * @param deviceInfo    设备信息（仅用于建号/登录记录，不参与授权判定）
 * @param os            客户端系统
 * @param clientVersion 客户端版本
 */
public record UserResolveRequest(long accountId, int zoneId, String deviceInfo, String os,
                                 String clientVersion) {

    public static final int MAX_DEVICE_BYTES = 1024;
    public static final int MAX_OS_BYTES = 64;
    public static final int MAX_CLIENT_VERSION_BYTES = 64;

    public UserResolveRequest(long accountId, int zoneId) {
        this(accountId, zoneId, "", "", "");
    }
}
