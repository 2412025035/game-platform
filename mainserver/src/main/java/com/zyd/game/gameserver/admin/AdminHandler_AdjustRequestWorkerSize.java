package com.zyd.game.gameserver.admin;

import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.compat.AdminSupport.WorkerAdjustOutcome;

/**
 * {@code adjust_request_worker_size}：运行时调整请求 worker 数。
 *
 * <p><b>为什么这条命令要区分三种结果</b>：它是运维在「服务变慢」时最先试的命令之一。
 * 如果自有引擎下直接抛 NPE（原先的实现经 {@code UserWorkerService} → userjob 客户端，
 * 而自有引擎没有那个客户端），现象是 GM 工具收到 {@code EXCEPTION} 而日志里只有一条空指针 ——
 * 运维会去查「为什么调整失败」，而真相是<b>这项能力在这个引擎上不存在</b>。
 *
 * <p><b>「不支持」也要回包并说明原因</b>：不回包等于客户端干等；
 * 只回 {@code EXECUTE_FAIL} 又会被读成「参数不对」。所以这里回 {@code EXECUTE_FAIL} +
 * 一句指名「worker 数是启动期配置」的说明，并指向文档。
 *
 * <p><b>并发</b>：无状态；命令在会话 lane 上串行执行。
 */
class AdminHandler_AdjustRequestWorkerSize extends AdminHandler {

	/** 「这项能力不存在」的说明：必须写明替代做法，否则运维只会反复重试。 */
	static final String UNSUPPORTED_MESSAGE =
			"当前引擎不支持运行时调整请求 worker 数：worker 数是启动期配置（handler.yaml），"
					+ "改它需要改配置并重启（见 archive/module-docs/mainserver/userjob-to-lane.md 第五节）";

	public AdminHandler_AdjustRequestWorkerSize(String description) {
		super(description);
	}

	@Override
	public void handleEvent(AdminRequestEvent event) {
		String[] cmdArgs = event.cmdArgs;
		if (cmdArgs == null || cmdArgs.length <= 0) {
			sendAdminResponse(AdminResultCode.WRONG_ARGUMENTS, "need indicate size!", event.session);
			return;
		}
		final int size;
		try {
			size = Integer.parseInt(cmdArgs[0].trim());
		} catch (NumberFormatException e) {
			// 不吞：把「参数不是数字」与「引擎拒绝」分开报，否则运维会以为是引擎问题。
			sendAdminResponse(AdminResultCode.WRONG_ARGUMENTS,
					String.format("size must be an integer, got \"%s\"", cmdArgs[0]), event.session);
			return;
		}
		if (size <= 0) {
			sendAdminResponse(AdminResultCode.WRONG_ARGUMENTS,
					String.format("size must be positive, got %d", size), event.session);
			return;
		}

		WorkerAdjustOutcome outcome = support().adjustRequestWorkerCount(size);
		if (outcome == WorkerAdjustOutcome.SUCCESS) {
			sendAdminResponse(AdminResultCode.SUCCESS, String.format("adjust size(%d) successfully", size), event.session);
			return;
		}
		if (outcome == WorkerAdjustOutcome.FAILED) {
			sendAdminResponse(AdminResultCode.EXECUTE_FAIL,
					String.format("adjust size(%d) rejected by the request executor", size), event.session);
			return;
		}
		// UNSUPPORTED（以及将来新增的取值）：明确说「这项能力不存在」，不要回一个含糊的失败。
		sendAdminResponse(AdminResultCode.EXECUTE_FAIL, UNSUPPORTED_MESSAGE, event.session);
	}

}
