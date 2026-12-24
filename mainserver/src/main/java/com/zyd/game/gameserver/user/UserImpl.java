package com.zyd.game.gameserver.user;

import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.zone.Zone;

import java.lang.ref.Cleaner;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

public class UserImpl implements User, AutoCloseable {

	private static final Cleaner CLEANER = Cleaner.create();

	private final Long userId;
	private final EnumMap<UserPropKey, Object> propMap = new EnumMap<>(UserPropKey.class);
	/** 仅保存 AutoCloseable 属性，供 Cleaner 兜底关闭；不能持有 propMap（其中属性可能反向持有 user，会阻止回收）。 */
	private final ConcurrentHashMap<UserPropKey, AutoCloseable> autoCloseableProps = new ConcurrentHashMap<>();
	private final Cleaner.Cleanable cleanable;
	/** 互斥用户属性惰性构建与 {@link #updateUserString()}，替代原先的 {@code synchronized (this)}。 */
	private final ReentrantLock stateLock = new ReentrantLock();
	// 作用：最新（最近）的Session标识，当session断线时，session引用将被移除，但标识保留
	private final UserSessionIdentifier latestSessionIdentifier = new UserSessionIdentifier();
	// 作用：在用户下线时，判定该对象是否可被重用，如果可以重用，则放入offlineCache中
	private final AtomicBoolean reusable = new AtomicBoolean(true);
	// 将下线
	private final AtomicBoolean willLogout = new AtomicBoolean(false);
	// 已下线
	private final AtomicBoolean isOffline = new AtomicBoolean(false);
	//
	private Zone zone;
	private boolean isActivateUser;
	//
	private volatile String userString = null;

	public UserImpl(Long userId) {
		this.userId = userId;
		this.propMap.put(UserPropKey.PROP_BUILD_SET, new UserPropBuildSet());
		this.cleanable = CLEANER.register(this, new AutoCloseableCleanup(userId, autoCloseableProps));
	}

	// =========== 对象重用操作 ==========

	public boolean isReusable() {
		return reusable.get();
	}

	public void setUnreusable() {
		reusable.set(false);
	}

	public void checkIn4OfflineCache() {
		// 置null
		this.zone = null;
		// 重登重连都清除快照（注意不是缓存哦）
		for (UserPropKey propKey : UserPropKey.values()) {
			Object propValue = getUserPropDirectly(propKey);
			if (propValue != null && propValue instanceof UserSnapshotProp) {
				UserSnapshotProp userSnapshotProp = (UserSnapshotProp) propValue;
				userSnapshotProp.pruneSnapshot();
			}
		}
	}

	public void checkOut4OfflineCache() {
		this.willLogout.set(false);
		this.isOffline.set(false);
	}

	// =========== 登录登出操作 ==========

	/**
	 * 登录：记下这条会话的标识（编号 + 注册时间 + IP）并挂到区服上。
	 *
	 * <p>标识取自会话本身而不是用户数据 —— 引擎按「编号 + 注册时间」找会话，
	 * 用别处拼出来的值会匹配不上（现象是回包/踢人静默丢弃）。
	 */
	public void login(com.zyd.game.engine.api.session.Session session, Zone zone, boolean isActivateUser) {
		this.latestSessionIdentifier.update(session);
		this.updateUserString();
		this.zone = zone;
		this.zone.login(this);
		this.isActivateUser = isActivateUser;
	}

	public void logout() {
		Zone zone = this.zone;
		zone.logout(this);
		this.zone = null;
		this.isActivateUser = false;
	}

	public boolean setWillLogout() {
		return willLogout.compareAndSet(false, true);
	}
	
	public void setOffline() {
		isOffline.compareAndSet(false, true);
	}

	public SessionIdentifier getSessionIdentifier() {
		return latestSessionIdentifier;
	}

	// =========== 实现接口 ==========

	@Override
	public Long getIdKey() {
		return userId;
	}

	@Override
	public String toString() {
		String userString = this.userString;
		if (userString == null) {
			this.updateUserString();
		}
		return this.userString;
	}

	private void updateUserString() {
		stateLock.lock();
		try {
			StringBuilder builder = new StringBuilder();
			builder.append("UserImpl[userId=");
			builder.append(userId);
			builder.append(", sessionId=");
			builder.append(latestSessionIdentifier.getSessionIdKey());
			builder.append(", ip=");
			builder.append(latestSessionIdentifier.getIP());
			builder.append("]");
			this.userString = builder.toString();
		} finally {
			stateLock.unlock();
		}
	}

	@Override
	public long getId() {
		return userId;
	}

	@SuppressWarnings("unchecked")
	@Override
	public <T> T deleteUserProp(UserPropKey propKey) {
		Objects.requireNonNull(propKey);
		autoCloseableProps.remove(propKey);
		return (T) propMap.remove(propKey);
	}

	@SuppressWarnings("unchecked")
	@Override
	public <T> T putUserProp(UserPropKey propKey, T propValue) {
		Objects.requireNonNull(propKey);
		if (propValue instanceof AutoCloseable) {
			autoCloseableProps.put(propKey, (AutoCloseable) propValue);
		} else {
			autoCloseableProps.remove(propKey);
		}
		return (T) propMap.put(propKey, propValue);
	}

	@SuppressWarnings("unchecked")
	@Override
	public <T> T getUserPropDirectly(UserPropKey propKey) {
		Objects.requireNonNull(propKey);
		return (T) propMap.get(propKey);
	}

	@SuppressWarnings("unchecked")
	@Override
	public <T> T getUserPropMaybeNull(UserPropKey propKey) {
		Objects.requireNonNull(propKey);
		return (T) propMap.get(propKey);
	}

	@SuppressWarnings("unchecked")
	@Override
	public <T> T getUserPropNotNull(UserPropKey propKey, UserPropBuilder<T> builder) {
		Objects.requireNonNull(propKey);
		Objects.requireNonNull(builder);
		Object propValue = propMap.get(propKey);
		if (propValue == null) {
			propValue = _getUserPropNotNull(propKey, builder);
		}
		return (T) propValue;
	}

	private <T> Object _getUserPropNotNull(UserPropKey propKey, UserPropBuilder<T> builder) {
		stateLock.lock();
		try {
			Object propValue = propMap.get(propKey);
			if (propValue == null) {
				UserPropBuildSet buildSet = (UserPropBuildSet) this.propMap.get(UserPropKey.PROP_BUILD_SET);
				buildSet.addPropKey(propKey);
				try {
					propValue = builder.build(this);
					Objects.requireNonNull(propValue, String.format("<UserImpl> build prop(key=%s) must be not null!", propKey));
					propMap.put(propKey, propValue);
				} catch (Throwable t) {
					throw new RuntimeException(String.format("<UserImpl> build prop(key=%s) error.", propKey), t);
				} finally {
					buildSet.removePropKey(propKey);
				}
			}
			return propValue;
		} finally {
			stateLock.unlock();
		}
	}

	@Override
	public Integer getSessionIdKey() {
		return latestSessionIdentifier.getSessionIdKey();
	}

	@Override
	public long getRegisterTimeNS() {
		return latestSessionIdentifier.getRegisterTimeNS();
	}

	@Override
	public String getIP() {
		return latestSessionIdentifier.getIP();
	}

	@Override
	public boolean identifierEquals(SessionIdentifier identifier) {
		return latestSessionIdentifier.identifierEquals(identifier);
	}

	@Override
	public Zone getZone() {
		return zone;
	}

	@Override
	public void close() {
		UserPropKey[] userPropKeys = UserPropKey.values();
		for (int i = userPropKeys.length - 1; i >= 0; i--) {
			UserPropKey propKey = userPropKeys[i];
			Object propValue = deleteUserProp(propKey);
			if (propValue instanceof AutoCloseable) {
				closePropQuietly(propKey, (AutoCloseable) propValue, userId);
			}
		}
		cleanable.clean();
	}

	// 兜底销毁。正常路径下对象在"离开离线缓存"时就已被销毁：
	// 过期与容量挤出由 OfflineUserCacheLifecycle 的淘汰回调销毁，换机器不复用由 UserManager.takeOfflineUser 销毁。
	// Cleaner 只覆盖漏网路径（例如 GM 的 remove_offline_user 把对象摘出缓存、但没人负责销毁）——
	// 它不保证执行、也不保证及时，所以是兜底而不是回收手段。
	private static void closePropQuietly(UserPropKey propKey, AutoCloseable autoCloseable, Long userId) {
		try {
			autoCloseable.close();
		} catch (Throwable t) {
			MainLogger.userLog.error("<UserImpl> auto close prop error. propKey={} userId={}", propKey, userId, t);
		}
	}

	/** Cleaner 清理动作：只持有 AutoCloseable 属性，不能捕获 UserImpl（否则对象永远无法被回收）。 */
	private static final class AutoCloseableCleanup implements Runnable {

		private final Long userId;
		private final ConcurrentHashMap<UserPropKey, AutoCloseable> autoCloseableProps;

		private AutoCloseableCleanup(Long userId, ConcurrentHashMap<UserPropKey, AutoCloseable> autoCloseableProps) {
			this.userId = userId;
			this.autoCloseableProps = autoCloseableProps;
		}

		@Override
		public void run() {
			UserPropKey[] userPropKeys = UserPropKey.values();
			for (int i = userPropKeys.length - 1; i >= 0; i--) {
				UserPropKey propKey = userPropKeys[i];
				AutoCloseable autoCloseable = autoCloseableProps.remove(propKey);
				if (autoCloseable != null) {
					closePropQuietly(propKey, autoCloseable, userId);
				}
			}
		}
	}

	// =========== 其他类结构 ==========

	private static class UserSessionIdentifier implements SessionIdentifier {

		private Integer sessionIdKey;
		private long registerTimeMS;
		private String ip;

		public UserSessionIdentifier() {
			super();
			this.sessionIdKey = 0;
			this.registerTimeMS = System.currentTimeMillis();
			this.ip = "unknown";
		}

		public void update(SessionIdentifier session) {
			this.sessionIdKey = session.getSessionIdKey();
			this.registerTimeMS = session.getRegisterTimeNS();
			this.ip = session.getIP();
		}

		@Override
		public Integer getSessionIdKey() {
			return sessionIdKey;
		}

		@Override
		public long getRegisterTimeNS() {
			return registerTimeMS;
		}

		@Override
		public String getIP() {
			return ip;
		}

		@Override
		public boolean identifierEquals(SessionIdentifier identifier) {
			// 编号可能被回收重用,加上注册时间的判断保证正确
			return getSessionIdKey().equals(identifier.getSessionIdKey()) && getRegisterTimeNS() == identifier.getRegisterTimeNS();
		}

		@Override
		public String toString() {
			return UserConst.buildSessionIdentifierDesc(this);
		}
	}

	private static class UserPropBuildSet {
		private final EnumSet<UserPropKey> propKeySet = EnumSet.noneOf(UserPropKey.class);

		public UserPropBuildSet() {
		}

		public void addPropKey(UserPropKey propKey) {
			if (!propKeySet.add(propKey)) {
				throw new RuntimeException(String.format("<UserPropBuildSet> prop(key=%s) is building, don't build it again!", propKey));
			}
		}

		public void removePropKey(UserPropKey propKey) {
			propKeySet.remove(propKey);
		}
	}

}
