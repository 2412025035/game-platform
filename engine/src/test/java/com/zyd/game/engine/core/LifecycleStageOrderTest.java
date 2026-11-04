package com.zyd.game.engine.core;
import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/**
 * 命令链按 {@link LifecycleStage} 排序的回归用例。
 * <h2>为什么要专门守这条</h2>
 * 排序改成"按阶段"之前，启动顺序等于装配代码里 {@code addCommand} 的书写行序 ——
 * 也就是说把某一行上移一行就能让传输层先于消息处理器启动，而<b>编译器、用例、评审都不会说话</b>。
 * 这几条用例把"顺序由阶段决定、与书写位置无关"钉死：只要有人把顺序改回"按书写位置"，
 * 它们就会失败。
 * <h2>为什么不用真的组件来测</h2>
 * 真实的命令（{@code EngineConfig}、{@code TransportManager}……）构造就要读配置、绑端口，
 * 用它测"顺序"会把网络与配置的偶发问题混进来。这里用只记录调用时机的替身命令，
 * 断言的是纯粹的排序语义。
 */
public class LifecycleStageOrderTest {

	/** 记录自己何时被 execute / rollback，阶段由构造参数指定。 */
	private static final class RecordingCommand extends Command {

		private final String name;
		private final LifecycleStage stage;
		private final List<String> log;

		RecordingCommand(String name, LifecycleStage stage, List<String> log) {
			this.name = name;
			this.stage = stage;
			this.log = log;
		}

		@Override
		public LifecycleStage stage() {
			return stage;
		}

		@Override
		protected void _executeOnce() {
			log.add("+" + name);
		}

		@Override
		protected void _rollbackOnce() {
			log.add("-" + name);
		}
	}

	/**
	 * 核心断言：<b>故意逆序加入</b>，执行顺序仍必须是阶段顺序。
	 * <p>
	 * 这条用例同时是"敏感性验证"的判据：把 {@link ListCommand#_executeOnce} 改回
	 * 遍历内部列表（即按加入顺序），它会立刻失败。
	 */
	@Test
	public void executesInStageOrderRegardlessOfInsertionOrder() throws Throwable {
		List<String> log = new ArrayList<String>();
		ListCommand chain = new ListCommand();
		chain.addCommand(new RecordingCommand("transport", LifecycleStage.TRANSPORT, log));
		chain.addCommand(new RecordingCommand("config", LifecycleStage.CONFIG, log));
		chain.addCommand(new RecordingCommand("logging", LifecycleStage.LOGGING, log));

		chain.execute();

		assertEquals("启动顺序必须由 LifecycleStage 决定，与 addCommand 的先后无关",
				Arrays.asList("+logging", "+config", "+transport"), log);
	}

	/** 关闭必须是启动顺序的严格逆序（后启动的先释放）。 */
	@Test
	public void rollbackRunsInReverseStageOrder() throws Throwable {
		List<String> log = new ArrayList<String>();
		ListCommand chain = new ListCommand();
		chain.addCommand(new RecordingCommand("transport", LifecycleStage.TRANSPORT, log));
		chain.addCommand(new RecordingCommand("config", LifecycleStage.CONFIG, log));
		chain.addCommand(new RecordingCommand("logging", LifecycleStage.LOGGING, log));

		chain.execute();
		log.clear();
		chain.rollback();

		assertEquals("回滚必须是启动顺序的逆序",
				Arrays.asList("-transport", "-config", "-logging"), log);
	}

	/**
	 * 同一阶段的多个命令保持"加入顺序"。
	 * <p>
	 * 这条守的是 {@code List.sort} 的<b>稳定性</b>：若换成不稳定排序（例如并行排序），
	 * 同一阶段的顺序会变成未定义 —— 而扩展模块之间的顺序是有业务含义的（配置里的出现顺序）。
	 */
	@Test
	public void sameStageKeepsInsertionOrder() throws Throwable {
		List<String> log = new ArrayList<String>();
		ListCommand chain = new ListCommand();
		chain.addCommand(new RecordingCommand("e1", LifecycleStage.EXTENSION, log));
		chain.addCommand(new RecordingCommand("e2", LifecycleStage.EXTENSION, log));
		chain.addCommand(new RecordingCommand("e3", LifecycleStage.EXTENSION, log));

		chain.execute();

		assertEquals("同阶段必须保持加入顺序（稳定排序）",
				Arrays.asList("+e1", "+e2", "+e3"), log);
	}

	/**
	 * 在 {@code _beforeExecuteOnce()} 钩子里补进来的命令同样参与排序。
	 * <p>
	 * 真实场景：{@code TransportManager} 就在这个钩子里把真正的传输引擎挂进自己的链。
	 * 如果排序发生在钩子<b>之前</b>，这些后加进来的命令就会按"加入顺序"排在最后，
	 * 表现为"传输引擎比所有东西都晚启动"—— 而链上其它命令的顺序看起来又是对的，很难定位。
	 */
	@Test
	public void commandsAddedByHookAreSortedToo() throws Throwable {
		final List<String> log = new ArrayList<String>();
		ListCommand chain = new ListCommand() {
			@Override
			protected void _beforeExecuteOnce() {
				// 钩子里加进来的命令阶段更早，必须排到前面
				addCommand(new RecordingCommand("hooked-logging", LifecycleStage.LOGGING, log));
			}
		};
		chain.addCommand(new RecordingCommand("transport", LifecycleStage.TRANSPORT, log));

		chain.execute();

		assertEquals("钩子里补进来的命令也必须按阶段排序",
				Arrays.asList("+hooked-logging", "+transport"), log);
	}

	/**
	 * {@link ListCommand#resolvedCommandOrder()} 必须就是执行顺序（可查询的顺序 = 真实顺序），
	 * 否则"用它排查启动顺序"会得到错误结论。
	 */
	@Test
	public void resolvedOrderMatchesExecutionOrder() {
		ListCommand chain = new ListCommand();
		chain.addCommand(new RecordingCommand("transport", LifecycleStage.TRANSPORT, new ArrayList<String>()));
		chain.addCommand(new RecordingCommand("config", LifecycleStage.CONFIG, new ArrayList<String>()));

		List<Command> order = chain.resolvedCommandOrder();

		assertEquals(2, order.size());
		assertEquals(LifecycleStage.CONFIG, order.get(0).stage());
		assertEquals(LifecycleStage.TRANSPORT, order.get(1).stage());
	}

	/**
	 * {@code resolvedCommandOrder()} 返回的是只读快照：调用它不能改动链本身，
	 * 调用方也不能用它改链（否则"排查用的视图"会变成"能改行为的入口"）。
	 */
	@Test
	public void resolvedOrderIsAReadOnlySnapshot() {
		ListCommand chain = new ListCommand();
		chain.addCommand(new RecordingCommand("a", LifecycleStage.CONFIG, new ArrayList<String>()));

		List<Command> order = chain.resolvedCommandOrder();
		try {
			order.add(new RecordingCommand("b", LifecycleStage.TRANSPORT, new ArrayList<String>()));
			fail("返回的列表必须是只读的");
		} catch (UnsupportedOperationException expected) {
			// 预期
		}
		assertEquals("取一次顺序不能改变链的内容", 1, chain.getCommandNum());
		assertEquals("两次取到的顺序必须一致（不能有副作用）", 1, chain.resolvedCommandOrder().size());
	}

	/** 组合节点自身不占阶段，这是 {@link LifecycleStage#COMPOSITE} 的唯一合法用法。 */
	@Test
	public void plainListCommandIsComposite() {
		assertEquals(LifecycleStage.COMPOSITE, new ListCommand().stage());
		assertTrue("COMPOSITE 必须排在枚举最后：它是哨兵值，不该插在真实阶段中间",
				LifecycleStage.COMPOSITE.ordinal() == LifecycleStage.values().length - 1);
	}
}
