package com.zyd.game.gameserver.user;

import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.misc.time.TimeParam;
import com.zyd.game.misc.time.TimeParamKey;
import com.zyd.game.misc.time.TimeParamProvider;

/**
 * 用户接口。
 *
 * <p><b>为什么它本身是一个会话标识</b>：登录回包、踢人通知、离线通知都直接把 {@code User}
 * 当收件人传给引擎（{@code ServerContext#sendCmdPbResponse} 收 {@code SessionIdentifier}）。
 * 让 {@code User} 实现标识接口，调用点就不必每次先取 {@code getSessionIdentifier()}。
 *
 * <p><b>标识内容</b>：编号 + 注册时间 + IP，取自该用户<b>最近一次登录</b>的会话；
 * 未登录过时是占位值（编号 0 / IP {@code unknown}）。
 *
 * @see UserPropKey 属性生存周期及说明
 */
public interface User extends com.zyd.game.engine.api.session.SessionIdentifier, TimeParamProvider {

	public Long getIdKey();

	public long getId();

	public Zone getZone();
	
	public <T> T getUserPropDirectly(UserPropKey propKey);

	public <T> T getUserPropMaybeNull(UserPropKey propKey);

	public <T> T putUserProp(UserPropKey propKey, T propValue);

	public <T> T deleteUserProp(UserPropKey propKey);

	public <T> T getUserPropNotNull(UserPropKey propKey, UserPropBuilder<T> builder);

	/**
	 * 「是不是同一条会话」：按 {@code sessionIdKey} <b>与</b> {@code registerTimeNS} 比较。
	 *
	 * <p><b>为什么必须比注册时间</b>：会话编号会被回收重用（引擎的 {@code SessionImpl.identifierEquals}
	 * 同时比这两项）。只比编号会把「同一条连接」和「编号被重用的新连接」判成同一条 ——
	 * 后果是踢人/离线通知发给刚重连上来的新会话，或者发给一个已经不属于该用户的对象，而且不报错。
	 *
	 * <p>为什么给默认实现：{@code UserImpl} 存的是「最近一次登录的会话标识」，
	 * 这条判据对任何实现都成立，写一次就够了。
	 */
	@Override
	default boolean identifierEquals(com.zyd.game.engine.api.session.SessionIdentifier other) {
		return other != null
				&& java.util.Objects.equals(getSessionIdKey(), other.getSessionIdKey())
				&& getRegisterTimeNS() == other.getRegisterTimeNS();
	}

	default void exportTimeParam(TimeParam timeParams) {
		timeParams.put(TimeParamKey.USER_REGISTER_TIME, UserService.instance.getUserData(this).getRegisterTime());
	}

}
