package com.zyd.game.gameserver.user.login;

import com.zyd.game.base.util.DesCrypt;
import com.zyd.game.base.util.Numbers;
import com.zyd.game.base.util.Strings;
import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.user.UserResultConst;
import com.zyd.game.gameserver.user.job.SessionHelper;
import com.zyd.game.gameserver.zone.Zone;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.util.Base64;

public class UserLoginParam4Normal extends UserLoginParam {

	private static final String CHARACTER_ENCODING = "UTF-8";// 编码
	// 该密钥与 web 侧 Cookie 服务的 E_KEY 常量一致
	private static final byte[] E_KEY = new byte[] { 'a', '2', 'c', '4', '5', 'e', '7', 'x' };

	private final String sessionId;
	private long userId = -1L;
	@SuppressWarnings("unused")
	private long uploadTimestamp = -1L;

	public UserLoginParam4Normal(String sessionId, int zoneId, boolean reconnect, String clientVersion, String deviceInfo, String os) {
		super(zoneId, reconnect, clientVersion, deviceInfo, os);
		this.sessionId = sessionId;
	}

	@Override
	public ResultConst preprocess(Zone zone) {
		if (sessionId == null || sessionId.length() > 250) {// 避免字符串超长带来性能损耗
			return UserResultConst.PARAM_ERROR;
		}
		String decryptUserInfo = decrypt(sessionId);
		if (decryptUserInfo == null) {
			return UserResultConst.PARAM_ERROR;
		}
		// userid|ip|timstamp
		String[] splitUserInfo = decryptUserInfo.split("\\|");
		if (splitUserInfo.length < 3) {
			return UserResultConst.PARAM_ERROR;
		}
		this.userId = Numbers.toLongOrZero(splitUserInfo[0]);
		this.uploadTimestamp = Numbers.toLongOrZero(splitUserInfo[2]);
		// 验证session会话
		String userSessionId = SessionHelper.getUserSessionId(zone, this.userId);
		if (userSessionId == null || !Strings.equals(sessionId, userSessionId)) {
			return UserResultConst.SESSION_WRONG;
		}
		// 「时间戳超时不让登录」（要求重新登录 web）那段校验**当前没有生效** —— 它在原实现里是
		// 注释掉的，所以 sessionId 没有有效期：只要 web 侧那份 session 还在，多久都能换到登录。
		// 恢复它的判据（三个常量都在 UserConst）：uploadTimestamp 与当前时间相差超过
		// RONG_XU_PIAN_CHA（2 分钟）或早于 WEB_SESSION_OUTTIME（24 小时）→ 返回 LOGIN_OUT_DATE(2007)，
		// 且受 ENABLE_BACK_DOOR（配置键 EnableBackdoor，缺省 false）控制是否放行。
		// 恢复前先确认 web 侧那份 session 的真实有效期与这三个值一致，否则会把正常玩家挡在门外。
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

	/*
	 * web 的加密格式如下 userid|ip|timstamp sb.append(user.getId()); sb.append('|'); sb.append(ip); sb.append('|'); sb.append(System.currentTimeMillis()); }
	 */
	private static String decrypt(String value) {
		try {
			if (Strings.isBlank(value)) return null;
			value = URLDecoder.decode(value, CHARACTER_ENCODING);
			byte[] data = Base64.getDecoder().decode(value.getBytes());
			return new String(DesCrypt.decrypt(data, E_KEY));
		} catch (UnsupportedEncodingException excp) {
			return null;
		}
	}
}
