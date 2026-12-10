package com.zyd.game.gameserver.user.record;

import com.zyd.game.base.util.Dates;
import com.zyd.game.gameserver.constant.TimeScope;
import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.event.EventBus;
import com.zyd.game.gameserver.event.user.UserOnlineSecondChangeEvent;
import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserData;
import com.zyd.game.gameserver.user.UserSerialDispatch;
import com.zyd.game.gameserver.user.UserService;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

public class UserOnlineRecord {

	public static JobContext createJobContext() {
		long delay = TimeScope.EVERY_DAY_AM_0.getDiffSeconds() * 1000L + 60_000L;// 距离0点60秒左右时
		long period = 24 * 60 * 60 * 1000L;
		return new JobContext(new Runnable() {
			@Override
			public void run() {
				// 不直接获取User对象列表，因为有可能处理过程中，玩家就已经下线了
				List<Long> onlineUserIdList = UserService.instance.getOnlineUserIdList();
				Date todayDate = Dates.todayDate();
				long zeroTimeMS = todayDate.getTime();
				List<Long> notTodayLoginUserIdList = new ArrayList<>();
				List<Long[]> notTodayLoginAccountIdAndUserIdList = new ArrayList<>();
				for (Long userId : onlineUserIdList) {
					User user = UserService.instance.getOnlineUserByUserId(userId);
					if (user == null) {
						continue;
					}
					UserOnlineRecord userOnlineRecord = getUserOnlineRecordMaybeNull(user);
					if (userOnlineRecord == null) {
						continue;
					}
					if (userOnlineRecord.loginTimeMS < zeroTimeMS) {
						notTodayLoginUserIdList.add(user.getIdKey());
						long accountId = UserData.getUserData(user).getAccountId();
						notTodayLoginAccountIdAndUserIdList.add(new Long[] { accountId, userId });
					}
					// 每个用户的保存派给<b>他自己的 Actor</b>：不同用户并行，不挤在这一个调度线程上。
					// 投不出去（actor 不可用 / 邮箱满）就当场做 —— 这是原有行为，不能因为换了通道而丢保存。
					final UserOnlineRecord toSave = userOnlineRecord;
					if (UserSerialDispatch.post(userId, toSave::save).noSuccess()) {
						toSave.save();
					}
				}
				// 这两条是「按库聚合」的批量写（一次 SQL 覆盖一批用户），保持同步：拆成按用户反而更慢。
				UserOnlineRecordDAO.increaseLoginCount(notTodayLoginUserIdList, todayDate);
				AccountOnlineRecordDAO.increaseLoginCount(notTodayLoginAccountIdAndUserIdList, todayDate);
			}
		}, ScheduleType.AtFixedRate, delay, period, TimeUnit.MILLISECONDS, "UserOnlineRecord");
	}

	public static JobContext createJobContextForTotalOnlineSecond() {
		return new JobContext(new Runnable() {
			@Override
			public void run() {
				// 不直接获取User对象列表，因为有可能处理过程中，玩家就已经下线了
				for (User onlineUser : UserService.instance.getOnlineUsers()) {
					UserService.instance.runIfOnline(onlineUser.getId(), user -> {
						EventBus.COMMON_SYN.post(new UserOnlineSecondChangeEvent(onlineUser));
					});
				}
			}
		}, ScheduleType.AtFixedRate, 0, 60, TimeUnit.SECONDS, "UserTotalOnlineRecord");
	}

	public static UserOnlineRecord getUserOnlineRecord(User user) {
		return user.getUserPropNotNull(UserPropKey.USER_ONLINE_RECORD, UserOnlineRecord::new);
	}
	
	public static UserOnlineRecord getUserOnlineRecordMaybeNull(User user) {
		return user.getUserPropMaybeNull(UserPropKey.USER_ONLINE_RECORD);
	}

	public static UserOnlineRecord removeUserOnlineRecord(User user) {
		return user.deleteUserProp(UserPropKey.USER_ONLINE_RECORD);
	}

	private static final int DAILY_MAX_ONLINE_SECONDS = 24 * 3600;
	private static final long DAILY_MILLISECONDS = 24 * 3600 * 1000L;

	private final User user;
	/** 互斥在线秒数跨天切分与落库快照提取，避免并发 {@link #save()} / {@link #getTodayOnlineSeconds()} 重复累加。 */
	private final ReentrantLock calcLock = new ReentrantLock();
	//
	private long loginTimeMS;
	private long calcOnlineStartTimeMS;
	private int calcDayOnlineSeconds;
	private int totalOnlineTimeSBeforeLogin;

	private UserOnlineRecord(User user) {
		super();
		this.user = user;
	}

	public void updateOnUserLogin(long loginTimeMS) {
		this.loginTimeMS = loginTimeMS;
		this.calcOnlineStartTimeMS = loginTimeMS;
		this.calcDayOnlineSeconds = UserOnlineRecordDAO.selectUserOnlineSeconds(user.getId(), Dates.toDate(loginTimeMS));
		this.totalOnlineTimeSBeforeLogin = UserOnlineRecordDAO.getUserTotalOnlineSeconds(user.getId());
	}

	public void updateOnUserLogout(long logoutTimeMS) {
		int totalOnlineSeconds = getTotalOnlineSeconds(logoutTimeMS);
		UserOnlineRecordDAO.setUserTotalOnlineSeconds(user.getId(), totalOnlineSeconds);
	}

	public int getTotalOnlineSeconds() {
		return getTotalOnlineSeconds(System.currentTimeMillis());
	}

	public int getTotalOnlineSeconds(long timeMs) {
		return this.totalOnlineTimeSBeforeLogin + (int) ((timeMs - loginTimeMS) / 1000L);
	}

	public int getTodayOnlineSeconds() {
		this.calculateAndSave(false);
		return this.calcDayOnlineSeconds;
	}

	public int getCurrentCumulatedOnlineSeconds() {
		long nowMS = System.currentTimeMillis();
		return (int) Math.min(Math.max(0, (nowMS - loginTimeMS) / 1000L), Integer.MAX_VALUE);
	}

	public void save() {
		// 顺手把之前失败的补上：这是「有界重试」的两个时机之一（另一个是关服排空之后）。
		// 失败不抛、不阻塞本次保存（队列自己记 WARN），所以放在 calculateAndSave 之前没有风险。
		UserOnlineSaveRetryQueue.retryPending();
		this.calculateAndSave(true);
	}

	private void calculateAndSave(boolean saveToday) {
		List<UserOnlineRecordDAO.OnlineRecord> recordList = new ArrayList<>();
		calcLock.lock();
		try {
			long nowMS = System.currentTimeMillis();
			Date todayDate = Dates.toDate(nowMS);
			long today0amMS = todayDate.getTime();
			long calcOnlineStartTimeMS = this.calcOnlineStartTimeMS;
			int calcDayOnlineSeconds = this.calcDayOnlineSeconds;
			if (today0amMS > calcOnlineStartTimeMS) {
				long escapedTimeMS = today0amMS - calcOnlineStartTimeMS;
				int escapedDays = (int) (escapedTimeMS / DAILY_MILLISECONDS);
				// 上次结算那天
				int onlineSeconds = Math.min(Math.max((int) (escapedTimeMS % DAILY_MILLISECONDS / 1000L) + calcDayOnlineSeconds, 0), DAILY_MAX_ONLINE_SECONDS);
				recordList.add(new UserOnlineRecordDAO.OnlineRecord(new Date(today0amMS - (escapedDays + 1) * DAILY_MILLISECONDS), onlineSeconds));
				// 全天在线
				for (int i = 0; i < escapedDays; i++) {
					recordList.add(new UserOnlineRecordDAO.OnlineRecord(new Date(today0amMS - (i + 1) * DAILY_MILLISECONDS), DAILY_MAX_ONLINE_SECONDS));
				}
				// 今天
				this.calcDayOnlineSeconds = (int) Math.min(Math.max(0, (nowMS - today0amMS) / 1000L), DAILY_MAX_ONLINE_SECONDS);
				this.calcOnlineStartTimeMS = nowMS;
			} else {
				int onlineSeconds = (int) Math.max(0, (nowMS - calcOnlineStartTimeMS) / 1000L);
				this.calcDayOnlineSeconds = Math.min(calcDayOnlineSeconds + onlineSeconds, DAILY_MAX_ONLINE_SECONDS);
				this.calcOnlineStartTimeMS = nowMS;
			}
			if (saveToday) {
				recordList.add(new UserOnlineRecordDAO.OnlineRecord(todayDate, this.calcDayOnlineSeconds));
			}
		} finally {
			calcLock.unlock();
		}
		persist(recordList);
	}

	/**
	 * 写两张表（用户维度 + 账号维度）；<b>失败时先把要写的行入队再抛出</b>。
	 *
	 * <p><b>为什么入队之后还要抛</b>：调用方 {@code UserHandler.onUserLogout} 依赖这个异常
	 * 决定「这次保存失败了」（记 ERROR），并且它下面的「写累计在线秒数」已经改成不受影响。
	 * 吞掉异常会让日志里看不出失败，而累计值照样写 —— 那就成了静默的半成功。
	 *
	 * <p><b>为什么要连 accountId 一起入队</b>：账号维度的表是另一张（{@code AccountOnlineRecord}），
	 * 拿不到 accountId 时只重试用户维度那张（见 {@code UserOnlineSaveRetryQueue}）。
	 */
	private void persist(List<UserOnlineRecordDAO.OnlineRecord> recordList) {
		long accountId = -1L;
		try {
			accountId = UserData.getUserData(user).getAccountId();
			UserOnlineRecordDAO.insertOrUpdateUserOnlineRecord(user.getId(), recordList);
			AccountOnlineRecordDAO.insertOrUpdateOnlineSeconds(accountId, user.getId(), recordList);
		} catch (Throwable t) {
			UserOnlineSaveRetryQueue.submit(user.getId(), accountId, recordList, t);
			throw t;
		}
	}
	
}
