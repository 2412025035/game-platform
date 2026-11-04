package com.zyd.game.engine.session;

import com.zyd.game.engine.api.constants.ConfigConst;
import com.zyd.game.engine.session.SessionScheduler.SessionScheduleCommand;
import com.zyd.game.engine.session.SessionScheduler.SessionScheduleType;
import com.zyd.game.engine.util.CopyAndClearList;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 会话关闭处理器，管理待关闭会话的缓冲和延迟关闭调度。
 * <p>
 * 使用 {@link CopyAndClearList} 缓冲待关闭的会话任务，
 * 支持：
 * <ul>
 *   <li>立即关闭：直接加入缓冲区</li>
 *   <li>延迟关闭：通过 {@link SessionScheduler} 定时后加入缓冲区</li>
 * </ul>
 * 会话标记为 willClose 后不再处理上行消息。
 */
public class CloseSessionHandler {

	private final SessionScheduler sessionScheduler;
	// 会话关闭任务缓冲池
	private final CopyAndClearList<SessionCloseTask> sessionCloseTaskBuffer = new CopyAndClearList<>(
			ConfigConst.SESSION_CLOSE_TASK_BUFFER_INITIAL_CAPACITY, ConfigConst.SESSION_CLOSE_TASK_BUFFER_SHRINK_SIZE);

	CloseSessionHandler(SessionScheduler sessionScheduler) {
		this.sessionScheduler = sessionScheduler;
	}

	public void addSessionCloseTask(SessionImpl sessionImpl, String reason) {
		addSessionCloseTaskAsyn(sessionImpl, reason, 0);
	}

	public void addSessionCloseTaskAsyn(SessionImpl sessionImpl, String reason, int delayMS) {
		if (sessionImpl == null || sessionImpl.isWillClose()) {
			//EngineLogger.defaultLog.warn("<SessionManager> addSessionCloseTaskAsyn failed{} reason={}", sessionImpl, reason);
			return;
		}
		if (!sessionImpl.setWillClose()) {
			//EngineLogger.defaultLog.warn("<SessionManager> addSessionCloseTaskAsyn failed{} reason={}", sessionImpl, reason);
			return;
		}
		if (delayMS <= 0) {
			sessionCloseTaskBuffer.add(new SessionCloseTask(sessionImpl, reason));
		} else {
			sessionScheduler.schedule(new SessionScheduleCommand(SessionScheduleType.Once, new Runnable() {
				@Override
				public void run() {
					sessionCloseTaskBuffer.add(new SessionCloseTask(sessionImpl, reason));
				}
			}, delayMS, 0, TimeUnit.MILLISECONDS));
		}
	}

	public List<SessionCloseTask> getSessionCloseTaskList() {
		return sessionCloseTaskBuffer.getCopyListAndClear();
	}
	
	public int getCloseSessionCount() {
		return sessionCloseTaskBuffer.size();
	}

}