package com.zyd.game.gameserver.user.login;

import com.zyd.game.base.util.Collects;
import com.zyd.game.gameserver.constant.IdGeneratorNames;
import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.counter.CounterProvider;
import com.zyd.game.gameserver.id.IdGenerator;
import com.zyd.game.gameserver.id.IdGeneratorProvider;
import com.zyd.game.gameserver.id.ZoneUserIdAllocator;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.gameserver.user.AccountDAO;
import com.zyd.game.gameserver.user.ChannelDAO;
import com.zyd.game.gameserver.user.UserDAO;
import com.zyd.game.gameserver.user.UserResultConst;
import com.zyd.game.gameserver.user.cache.TestAccountResolveCache;
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.misc.key.CounterKeys;

import java.util.List;

public class UserLoginParam4Test extends UserLoginParam {

	private final String account;
	private long userId = -1L;

	public UserLoginParam4Test(String account, int zoneId, boolean reconnect, String clientVersion, String deviceInfo, String os) {
		super(zoneId, reconnect, clientVersion, deviceInfo, os);
		this.account = account;
	}

	@Override
	public ResultConst preprocess(Zone zone) {
		// 解析分两步、各自单飞（见 TestAccountResolveCache）：原来的写法是 check-then-act，
		// 同一账号的 N 条连接同时登录会各建一个账号（2026-10-29 实测 4 线程 → 4 个 userId）。
		// 注意这里不能用「加锁 + 重新读」来修：两处读（Channel2Account0 与计数器）都不是主库读，
		// 读不到新值就照样建第二个账号。
		Long accountId = TestAccountResolveCache.resolveAccountId(account, this::resolveOrCreateAccountId);
		if (accountId == null) {
			// 原来这里会 NPE 并被外层包成 ZONE_IS_CLOSING，报错方向完全不对；显式回参数错误。
			return UserResultConst.PARAM_ERROR;
		}
		Long userId = TestAccountResolveCache.resolveUserId(accountId, zone.getZoneId(),
				() -> resolveOrCreateUserId(accountId, zone));
		if (userId == null) {
			return UserResultConst.PARAM_ERROR;
		}
		this.userId = userId;
		return UserResultConst.SUCCESS;
	}

	/**
	 * 查或建账号 id（持久路径）。只在缓存未命中时调用。
	 *
	 * <p>三步都是「查不到就建」：{@code Channel2Account0} → 计数器 {@code TEST_ACCOUNT} → ID 生成器。
	 * 前两步是历史遗留的两套索引，本方法不改它们的语义，只保证同一账号在本进程内只走一次。
	 */
	private Long resolveOrCreateAccountId() {
		// 获取accountId，不存在即创建
		Long accountId = ChannelDAO.instance.getAccountId4Test(account);
		if (accountId != null) {
			return accountId;
		}
		accountId = CounterProvider.instance().getConfigDbCounter().getLong(0, CounterKeys.TEST_ACCOUNT.buildKey(account));
		if (accountId > 0) {
			return accountId;
		}
		IdGenerator idGenerator = IdGeneratorProvider.instance.getDbIdGenerator(IdGeneratorNames.ACCOUNT_ID_GENERATOR);
		accountId = idGenerator.nextId();
		AccountDAO.insertAccountData(AccountDAO.router(), accountId);
		CounterProvider.instance().getConfigDbCounter().set(0, CounterKeys.TEST_ACCOUNT.buildKey(account), accountId);
		return accountId;
	}

	/**
	 * 查或建 userId（持久路径）。只在缓存未命中时调用。
	 *
	 * <p>合服后同一个账号在多份区服资源里各有一条映射，这里按「目标区服的 zoneId」挑；
	 * 挑不到才新建 —— 与原实现一致，不要改成「按资源列表第一条」，那会在合服服上建出多余的 userId。
	 *
	 * <p><b>建号用哪个原始区号由这里确认</b>（{@link UserIdZoneConfirmation}）：
	 * 已有映射 → 以映射的区号为准，并校验 userId 的十进制前缀与它一致（旧模型的号直接报错）；
	 * 首次登录 → 用本次解析出的区服，且必须属于本单元。号由 {@link ZoneUserIdAllocator} 发
	 * （{@code originZoneId * 10_000_000 + seq}），不再用 {@code user4zone<N>} 的 6 位号。
	 */
	private Long resolveOrCreateUserId(long accountId, Zone zone) {
		List<Integer> unitZoneIds = zone.getZoneResource().getResourceConfig().getZoneIdList();
		// 获取userId，不存在即创建
		// 考虑合服的情况
		List<AccountDAO.ZoneIdUserId> zoneIdUserIdList = AccountDAO.selectZoneIdUserIdByAccountZone(
				AccountDAO.router(), accountId, unitZoneIds);
		if (Collects.isEmpty(zoneIdUserIdList)) {
			int originZoneId = UserIdZoneConfirmation.confirmCreationZone(zone.getZoneId(), unitZoneIds);
			long newUserId = ZoneUserIdAllocator.nextUserId(originZoneId);
			AccountDAO.insertAccount2Zone(AccountDAO.router(), accountId, originZoneId, newUserId);
			UserDAO.insertUserData(UserDAO.userDataCatalog(), newUserId, accountId, originZoneId);
			MainLogger.defaultLog.info("<UserLoginParam4Test> 测试账号建号：accountId={} originZoneId={} userId={}",
					accountId, originZoneId, newUserId);
			return newUserId;
		}
		AccountDAO.ZoneIdUserId existing = zoneIdUserIdList.stream()
				.filter(zu -> zu.zoneId == zone.getZoneId())
				.findFirst()
				.orElse(zoneIdUserIdList.get(0));
		long userId = UserIdZoneConfirmation.confirmExisting(existing.userId, existing.zoneId, unitZoneIds);
		if (existing.zoneId != zone.getZoneId()) {
			// 玩家注册在别的区（同一单元）：以映射为准，并把这件事打出来 —— 否则「请求 8 区、实际落在 7 区」
			// 只能靠猜。
			MainLogger.defaultLog.info("<UserLoginParam4Test> 测试账号复用已有号：accountId={} 请求 zoneId={}"
							+ " 但原始区号={} userId={}（同单元内以注册区为准）",
					accountId, zone.getZoneId(), existing.zoneId, userId);
		}
		return userId;
	}

	@Override
	public long getUserId() {
		return userId;
	}

	@Override
	public boolean isTest() {
		return true;
	}

}
