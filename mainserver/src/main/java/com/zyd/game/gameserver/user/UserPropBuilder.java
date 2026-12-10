package com.zyd.game.gameserver.user;

@FunctionalInterface
public interface UserPropBuilder<T> {

	/**
	 * @param user
	 * @return 用户属性 NOT NULL
	 * @throws Throwable
	 */
	public T build(User user) throws Throwable;

}
