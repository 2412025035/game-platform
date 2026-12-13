package com.zyd.game.gameserver.admin;

import com.zyd.game.base.util.Strings;
import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.peer.UserCallDispatcher;
import com.zyd.game.gameserver.peer.UserCallRuntime;
import com.zyd.game.gameserver.user.UserConst;
import com.zyd.game.gameserver.user.UserService;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * {@code kick_out_user}：踢用户下线。
 *
 * <h2>两种参数走两条语义，不能混</h2>
 * <ul>
 *   <li><b>{@code *} / {@code all}</b> —— 「这台服上的所有人」。保持<b>本地</b>语义：不扇出、不按用户
 *       去问对端。跨服广播「全服踢人」是另一个命令（{@code reload_config kick}），两条路径各管一件事。</li>
 *   <li><b>显式 user id</b> —— 走 {@link UserCallDispatcher}：<b>本地优先</b>，本地没有才逐个问
 *       {@code UserCallConfig} 里的候选对端。这是 RPC04 的按用户投递链路。</li>
 * </ul>
 *
 * <h2>应答要给出逐用户结论</h2>
 * 只回「踢了几个」会让「不在线」与「对端没给出结论」混在一起。每行带
 * {@code kicked / reason / detail / requestId}：运维据此判断该重发（{@code FAILED}）
 * 还是该改配置（{@code NO_ROUTE}）或放弃（{@code USER_OFFLINE}），而不是靠猜。
 * {@code requestId} 也用于核对「超时 ≠ 未执行」—— 对端日志里有它，就说明请求到了。
 *
 * <h2>为什么保留可覆写的取数方法</h2>
 * {@code UserService} 是进程单例，类初始化就去读引擎配置；用例直接引用它会把引擎拉起来。
 * {@link #onlineUserIdsForAll()} / {@link #kickOutLocally(long, String)} /
 * {@link #userCallDispatcher()} 三个接缝让用例能不碰全局状态地验证两条路径。
 */
class AdminHandler_KickOutUser extends AdminHandler {

	/** 命令名（GM 工具按它发；改它等于改线上命令）。 */
	static final String COMMAND = "kick_out_user";

	public AdminHandler_KickOutUser(String description) {
		super(description);
	}

	@Override
	public void handleEvent(AdminRequestEvent event) {
		if (event.cmdArgs.length <= 0) {
			sendAdminResponse(AdminResultCode.WRONG_ARGUMENTS, "need indicate args, like: kick_out_user *|all|userId0[,userId1,userId2...] [kickOutPrompt]",
					event.session);
			return;
		}
		String args0 = event.cmdArgs[0];
		String kickOutPrompt = UserConst.KICK_OUT_PROMPT_ADMIN_KICK_OUT;
		if (event.cmdArgs.length > 1 && Strings.isNotEmpty(event.cmdArgs[1])) {
			kickOutPrompt = event.cmdArgs[1];
		}
		if ("*".equals(args0) || "all".equalsIgnoreCase(args0)) {
			handleAllLocal(kickOutPrompt, event);
			return;
		}
		handleExplicitUserIds(toDistinctUserIdList(args0), kickOutPrompt, event);
	}

	/** {@code *} / {@code all}：只踢本进程在线的人（协议不变，应答形状与改造前一致）。 */
	private void handleAllLocal(String kickOutPrompt, AdminRequestEvent event) {
		List<Long> distinctUserIdList = onlineUserIdsForAll();
		List<Long> handleUserIdList = new ArrayList<>();
		for (Long userId : distinctUserIdList) {
			if (kickOutLocally(userId, kickOutPrompt)) {
				handleUserIdList.add(userId);
			}
		}
		StringBuilder sb = new StringBuilder(126).append('\n');
		sb.append("total kick out user num=").append(handleUserIdList.size()).append('\n');
		sb.append("kicked out user id list=").append(Strings.join(handleUserIdList, ',')).append('\n');
		sendAdminResponse(AdminResultCode.SUCCESS, sb.toString(), event.session);
	}

	/** 显式 id：本地优先，再按候选对端逐个问；逐用户给结论。 */
	private void handleExplicitUserIds(List<Long> distinctUserIdList, String kickOutPrompt, AdminRequestEvent event) {
		Optional<UserCallDispatcher> dispatcher = userCallDispatcher();
		String commandId = UUID.randomUUID().toString();
		int kicked = 0;
		int offline = 0;
		int noRoute = 0;
		int failed = 0;
		StringBuilder sb = new StringBuilder(160 + distinctUserIdList.size() * 96).append('\n');
		for (Long userId : distinctUserIdList) {
			// requestId 必须**按用户**派生：去重表只按 id 判重，一批共用一个 id 会让
			// 第二个用户被当成「重复投递」而不执行。
			String requestId = commandId + "/" + userId;
			UserCallDispatcher.Outcome outcome = dispatcher.isPresent()
					? dispatcher.get().kickOut(userId, kickOutPrompt, requestId)
					: localFallback(userId, kickOutPrompt);
			if (outcome.kicked()) {
				kicked++;
			} else if (UserCallDispatcher.Outcome.USER_OFFLINE.equals(outcome.reason())) {
				offline++;
			} else if (UserCallDispatcher.Outcome.NO_ROUTE.equals(outcome.reason())) {
				// 配置问题单独计数：它既不是「不在线」，也不是「对端没给结论」——
				// 运维要做的是补库（ZoneUnit.NodeId / nodeconfig），而不是重发。
				noRoute++;
			} else {
				failed++;
			}
			sb.append("  userId=").append(userId)
					.append(" requestId=").append(requestId)
					.append(" kicked=").append(outcome.kicked())
					.append(" reason=").append(outcome.reason())
					.append(" detail=").append(oneLine(outcome.detail()))
					.append('\n');
		}
		String summary = "kick_out_user total=" + distinctUserIdList.size()
				+ " kicked=" + kicked + " offline=" + offline + " noRoute=" + noRoute + " failed=" + failed;
		sendAdminResponse(failed == 0 && noRoute == 0 ? AdminResultCode.SUCCESS : AdminResultCode.EXECUTE_FAIL,
				"\n" + summary + "\n" + sb.substring(1), event.session);
	}

	/** 未安装投递器（启动未完成 / 用例直调）：保持本地直调，但结论形状不变。 */
	private UserCallDispatcher.Outcome localFallback(long userId, String kickOutPrompt) {
		try {
			if (kickOutLocally(userId, kickOutPrompt)) {
				return new UserCallDispatcher.Outcome(true, UserCallDispatcher.Outcome.OK, "local（未启用跨进程投递）");
			}
			return new UserCallDispatcher.Outcome(false, UserCallDispatcher.Outcome.USER_OFFLINE,
					"本地不在线（未启用跨进程投递）");
		} catch (RuntimeException e) {
			// Redis 撤销失败不能中断同批后续用户，也不能把“结果未知”报成离线。
			return new UserCallDispatcher.Outcome(false, UserCallDispatcher.Outcome.FAILED,
					"本地执行异常（未启用跨进程投递）：" + e.getClass().getSimpleName());
		}
	}

	/** 把明细折成一行：逐用户明细必须一人一行，换行会把表格拆坏。 */
	private static String oneLine(String detail) {
		if (detail == null || detail.isEmpty()) {
			return "";
		}
		return detail.replace('\r', ' ').replace('\n', ' ').trim();
	}

	/** {@code *} / {@code all} 的取数口（用例接缝）。 */
	List<Long> onlineUserIdsForAll() {
		return UserService.instance.getOnlineUserIdList();
	}

	/** 本地踢人（用例接缝）。 */
	boolean kickOutLocally(long userId, String kickOutPrompt) {
		return UserService.instance.kickOutUser4Amdin(userId, kickOutPrompt);
	}

	/** 投递器（用例接缝）；启动完成后生产环境总是存在。 */
	Optional<UserCallDispatcher> userCallDispatcher() {
		return UserCallRuntime.current();
	}

	private static List<Long> toDistinctUserIdList(String str) {
		List<Long> userIdList = Strings.splitToLongs(str, ",");
		List<Long> distinctUserIdList = new ArrayList<>(userIdList.size());
		for (Long userId : userIdList) {
			if (!distinctUserIdList.contains(userId)) {
				distinctUserIdList.add(userId);
			}
		}
		return distinctUserIdList;
	}
}
