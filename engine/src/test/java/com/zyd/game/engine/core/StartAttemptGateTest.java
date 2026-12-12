package com.zyd.game.engine.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link StartAttemptGate} 的回归用例。
 * <h2>为什么这道闸门值得单测</h2>
 * 它守的是"引擎实例只能启动一次"。改成按阶段排序之前，第二次 {@code start()} 的后果是
 * <b>静默半启动</b>：新建的短命命令（EngineLogger/StartupBanner）重新跑一遍，
 * 长期持有的组件（配置/扩展/传输层）被 CAS 拦住，而 {@code isRunning} 照样置为 true。
 * 现象是"日志显示启动成功，但没有任何端口在监听"。
 * <p>
 * 抽成独立类就是为了能在用例里验证这条不变量 —— 否则要真起一个引擎（读配置、绑端口）
 * 才能测到它，而那种用例既慢又依赖环境。
 * <p>
 * 注意本类不是线程安全的（由 {@code GameServerEngine.mainLock} 保护），
 * 所以这里不做并发用例；并发正确性由"三个状态在同一把锁下一起判断"保证。
 */
public class StartAttemptGateTest {

	@Test
	public void firstAttemptIsAllowed() {
		StartAttemptGate gate = new StartAttemptGate();

		assertTrue("第一次启动必须放行", gate.tryBegin());
	}

	@Test
	public void secondAttemptIsRefused() {
		StartAttemptGate gate = new StartAttemptGate();
		gate.tryBegin();

		assertFalse("第二次启动必须被拒绝（否则会得到静默半启动的实例）", gate.tryBegin());
		assertFalse("被拒绝之后不能又变回可启动", gate.tryBegin());
	}

	/**
	 * 失败的启动同样消耗掉这次机会。
	 * <p>
	 * 这条容易被"改成更宽松"：直觉上"启动失败了当然应该允许重试"。
	 * 但失败时命令链可能已经执行了一部分（日志已初始化、pid/port 状态文件已写入），
	 * 而回滚只保证"执行过的会回滚"，不保证"可以重来"；重来会执行到与首次不同的子集。
	 * 所以闸门在<b>尝试</b>时就关闭，而不是在成功时。
	 */
	@Test
	public void attemptIsConsumedEvenIfTheStartFails() {
		StartAttemptGate gate = new StartAttemptGate();
		assertTrue(gate.tryBegin());

		// 模拟：启动过程失败，调用方没有回滚闸门（也不应该回滚）
		assertFalse("失败之后仍然不允许重试：重试会执行到与首次不同的命令子集",
				gate.tryBegin());
	}
}
