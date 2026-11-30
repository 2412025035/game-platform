package com.zyd.game.engine.core;
import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * 命令链（Composite 模式），将多个 {@link Command} 组合成有序的启动/关闭序列。
 * <p>
 * 执行(execute)时：按**阶段顺序**（{@link Command#stage()} 的枚举声明顺序）依次执行各子命令。
 * 回滚(rollback)时：按同一顺序的逆序依次回滚各子命令，确保后启动的资源先释放。
 * <p>
 * <b>顺序从哪来（这条是重点）</b>：顺序**不是**"{@code addCommand} 的调用先后"，
 * 而是每个子命令自己声明的阶段。同一阶段的多个子命令保持加入顺序（{@link List#sort} 是稳定排序）。
 * 这样做的理由是：过去顺序只存在于装配代码的行序里，把一行上移一行就能改变启动顺序，
 * 而编译器、用例与评审都不会说话；现在改顺序必须改 {@link LifecycleStage}，
 * 在装配代码里调换两行不会生效。
 * <p>
 * <b>阶段排序发生在 hook 之后</b>：子类可以在 {@link #_beforeExecuteOnce()} 里
 * {@code addCommand}（例如传输层把自己真正的引擎挂进来），这些命令同样参与排序。
 * 因此 {@link #_beforeExecuteOnce()} 里加进来的命令也必须有正确的 {@code stage()}。
 * <p>
 * 提供了钩子方法（_beforeExecuteOnce, _afterExecuteOnce 等）供子类在
 * 命令链执行前后插入自定义逻辑。
 *
 * @see Command
 * @see LifecycleStage
 * @see com.zyd.game.engine.GameServerEngine
 */
public class ListCommand extends Command {

	private final ArrayList<Command> commandList = new ArrayList<Command>();

	final public ListCommand addCommand(Command command) {
		if (command == null) {
			throw new NullPointerException();
		}
		this.commandList.add(command);
		return this;
	}

	final public int getCommandNum() {
		return commandList.size();
	}

	/**
	 * 组合节点自身不占阶段：它的位置由子命令各自的阶段决定。
	 * <p>
	 * 若本类被当作**普通命令**放进另一条命令链（例如把传输层的命令链写入引擎命令链），
	 * 子类必须覆盖本方法声明自己占据的阶段，否则会按 {@link LifecycleStage#COMPOSITE}
	 * 排在最后 —— 表现为"它比所有东西都晚启动"。
	 */
	@Override
	public LifecycleStage stage() {
		return LifecycleStage.COMPOSITE;
	}

	/**
	 * 按阶段排序后的子命令序列（只读快照，不改动内部列表）。
	 * <p>
	 * 用途有两个：一是执行/回滚都走它，保证"看到的顺序就是执行的顺序"；
	 * 二是排查时可以直接问"这条链实际会按什么顺序启动"，不必去读装配代码的行序。
	 * <p>
	 * 注意返回的是**快照**：调用之后往链里 {@code addCommand} 不会反映到已取得的列表上。
	 *
	 * @return 不可变的、已按阶段稳定排序的子命令列表
	 */
	final public List<Command> resolvedCommandOrder() {
		List<Command> ordered = new ArrayList<Command>(commandList);
		ordered.sort(Comparator.comparingInt((Command command) -> command.stage().ordinal()));
		return Collections.unmodifiableList(ordered);
	}

	/**
	 * 一般用于在执行前添加Command
	 * 
	 * @throws Throwable
	 *             允许抛出异常
	 */
	protected void _beforeExecuteOnce() throws Throwable {
	}

	protected void _afterExecuteOnce() throws Throwable {
	}

	protected void _beforeRollbackOnce() {
	}

	protected void _afterRollbackOnce() {
	}

	@Override
	final protected void _executeOnce() throws Throwable {
		_beforeExecuteOnce();
		// 排序必须在 _beforeExecuteOnce() 之后：那个钩子可能往链里补命令
		// （TransportManager 就在里面挂上真正的传输引擎），补进来的也要一起排序。
		for (Command command : resolvedCommandOrder()) {
			command.execute();
		}
		_afterExecuteOnce();
	}

	@Override
	final protected void _rollbackOnce() {
		_beforeRollbackOnce();
		List<Command> ordered = resolvedCommandOrder();
		for (int backIndex = ordered.size() - 1; backIndex >= 0; backIndex--) {
			ordered.get(backIndex).rollback();
		}
		_afterRollbackOnce();
	}

}
