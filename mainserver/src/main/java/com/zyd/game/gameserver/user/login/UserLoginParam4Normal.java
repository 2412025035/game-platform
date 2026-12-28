package com.zyd.game.gameserver.user.login;

import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.user.UserResultConst;
import com.zyd.game.gameserver.user.job.SessionHelper;
import com.zyd.game.gameserver.user.job.SessionTokenRecord;
import com.zyd.game.gameserver.zone.Zone;

import java.util.Optional;

/**
 * 正式登录的入参：客户端带来登录网关签发的<b>不透明会话 token</b>。
 *
 * <p><b>协议（2026-12-11 起）</b>：token 只是索引，本身不含用户信息：
 * <ol>
 *   <li>按 token 读 {@code st_{token}} → 得到 userId / accountId / ip / zoneId；</li>
 *   <li>读 {@code si_{userId}} → 必须是同一个 token（防止旧 token 在轮换后仍然可用）；</li>
 *   <li>两次比较都用常量时间，避免按时间差逐位猜 token。</li>
 * </ol>
 *
 * <p><b>为什么不再本地解密</b>：旧方案是 DES 密文 {@code userId|ip|timestamp}，
 * 解出来就能伪造合法值，且 token 泄漏用户 id 与 IP。新方案可撤销、可轮换，
 * 撤销后 {@code st_} 键一删，下一次登录立即失败（见 archive/plans/done/login-gateway-plan.md §5）。
 *
 * <p><b>有效期</b>：由 Redis TTL 强制（网关签发时设置），这里不再比较时间戳，
 * 也不依赖客户端时钟。
 */
public class UserLoginParam4Normal extends UserLoginParam {

    private final String sessionId;
    private long userId = -1L;

    public UserLoginParam4Normal(String sessionId, int zoneId, boolean reconnect, String clientVersion, String deviceInfo, String os) {
        super(zoneId, reconnect, clientVersion, deviceInfo, os);
        this.sessionId = sessionId;
    }

    /**
     * 常量时间比较：普通 equals 会在第一个不同字符处提前返回，时间差可被利用。
     */
    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return java.security.MessageDigest.isEqual(
                a.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                b.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Override
    public ResultConst preprocess(Zone zone) {
        if (sessionId == null || sessionId.isBlank() || sessionId.length() > 250) {// 避免超长字符串带来性能损耗
            return UserResultConst.PARAM_ERROR;
        }
        Optional<SessionTokenRecord> record = SessionHelper.findSessionByToken(zone, sessionId);
        if (record.isEmpty()) {
            return UserResultConst.SESSION_WRONG;
        }
        long tokenUserId = record.get().userId();
        // 校验会话仍有效：si_{userId} 必须指向本 token（轮换/踢人后旧 token 立即失效）。
        String userSessionId = SessionHelper.getUserSessionId(zone, tokenUserId);
        if (!constantTimeEquals(sessionId, userSessionId)) {
            return UserResultConst.SESSION_WRONG;
        }
        this.userId = tokenUserId;
        return UserResultConst.SUCCESS;
    }

    @Override
    public long getUserId() {
        return userId;
    }

    @Override
    public boolean isTest() {
        return false;
    }
}
