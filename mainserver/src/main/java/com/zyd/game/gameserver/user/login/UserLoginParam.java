package com.zyd.game.gameserver.user.login;

import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.user.UserConstTextIdHelper;
import com.zyd.game.gameserver.user.UserResultConst;
import com.zyd.game.gameserver.user.playstate.OwnerPlayStates;
import com.zyd.game.gameserver.user.playstate.PlayState;
import com.zyd.game.gameserver.user.playstate.PlayStateService;
import com.zyd.game.gameserver.zone.Zone;

import java.io.Serializable;

public abstract class UserLoginParam implements Serializable {
	private static final long serialVersionUID = 1L;

	protected final int zoneId;
	protected final boolean reconnect;
	protected final String clientVersion;
	protected final String deviceInfo;
	protected final String os;

	public UserLoginParam(int zoneId, boolean reconnect, String clientVersion, String deviceInfo, String os) {
		super();
		this.zoneId = zoneId;
		this.reconnect = reconnect;
		this.clientVersion = clientVersion;
		this.deviceInfo = deviceInfo;
		this.os = os;
	}

	/**
	 * 登录参数自己的校验（目前只有「冻结」一条）。
	 *
	 * <p><b>2026-11-16 起返回自有契约 {@link LoginRegisterPlan.Validation}</b>：原先返回外部任务框架的
	 * 校验结果类型，它带一个只对那套框架有意义的会话标识字段；那条路径已删，登录的串行化由引擎 lane 按
	 * {@code sessionIdKey} 负责（见 {@link LocalRegisterDriver}），不需要这个标识。
	 *
	 * <p><b>为什么不再收会话句柄参数</b>：那个参数原先只用于构造那套框架的会话标识。
	 * 留着不用会让调用方以为「这里还会碰会话」。
	 */
	public LoginRegisterPlan.Validation registerValidate() {
		OwnerPlayStates userPlayStates = PlayStateService.instance.getUserPlayStates(getUserId());
		if (userPlayStates.forceUpdate().isEffective(PlayState.FREEZE)) {
			return LoginRegisterPlan.Validation.failed(UserResultConst.USER_FREEZE, UserConstTextIdHelper.KICK_OUT_USER_FREEZE);
		}
		return LoginRegisterPlan.Validation.OK;
	}

	abstract public ResultConst preprocess(Zone zone);

	abstract public long getUserId();

	abstract public boolean isTest();

}
