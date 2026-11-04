package com.zyd.game.engine.core;
import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

/**
 * {@link Command} 的"单次执行"语义回归。
 * <h2>为什么这些语义值得单独守</h2>
 * 引擎的"一个实例只能启动一次"这条不变量，最终落在 {@code Command} 的
 * {@code AtomicBoolean} 上：{@code execute} 只生效一次、{@code rollback} 只生效一次、
 * 且 {@code rollback} 之后不能再 {@code execute}。这几条一旦被放松，
 * 命令链就会变成"能重复跑但每次跑的子集不同"，而失败方式是<b>静默</b>的
 * （不报错，只是有些组件没启动）。
 * <p>
 * 尤其是"回滚后不能再执行"这条：它正是"引擎不能重启"的技术原因之一。
 * 如果将来有人放开它，必须同时解决"组件是构造期创建的、actor runtime 关闭不可逆"这两个问题，
 * 而不是只改这里的布尔量。
 */
public class CommandSingleUseTest {

	/** 记录 execute / rollback 次数的替身命令。 */
	private static final class CountingCommand extends Command {

		private final List<String> log = new ArrayList<String>();

		@Override
		public LifecycleStage stage() {
			return LifecycleStage.CONFIG;
		}

		@Override
		protected void _executeOnce() {
			log.add("execute");
		}

		@Override
		protected void _rollbackOnce() {
			log.add("rollback");
		}
	}

	@Test
	public void executeRunsOnlyOnce() throws Throwable {
		CountingCommand command = new CountingCommand();
		command.execute();
		command.execute();
		command.execute();

		assertEquals("重复 execute 必须无效（否则命令链会被执行多遍）",
				1, command.log.size());
	}

	@Test
	public void rollbackBeforeExecuteIsNoOp() {
		CountingCommand command = new CountingCommand();

		command.rollback();

		assertTrue("没执行过就回滚必须什么都不做：启动中途失败时会回滚整条链，"
						+ "其中大部分命令还没执行过", command.log.isEmpty());
	}

	@Test
	public void rollbackRunsOnlyOnce() throws Throwable {
		CountingCommand command = new CountingCommand();
		command.execute();
		command.rollback();
		command.rollback();

		assertEquals(2, command.log.size());
		assertEquals("execute", command.log.get(0));
		assertEquals("rollback", command.log.get(1));
	}

	/**
	 * 回滚之后不能再执行 —— 这条就是"引擎实例不能重启"的底层依据。
	 * <p>
	 * 若这条被改成"可以再执行"，必须一并回答：长期持有的组件（config/transportManager……）
	 * 如何重新初始化？已关闭的 actor runtime 如何重新拉起？
	 */
	@Test
	public void cannotExecuteAfterRollback() throws Throwable {
		CountingCommand command = new CountingCommand();
		command.execute();
		command.rollback();

		command.execute();

		assertEquals("回滚后 execute 必须无效（Command 是一次性的）",
				2, command.log.size());
	}
}
