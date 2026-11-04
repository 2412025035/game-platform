package com.zyd.game.windowbench.fleet.cmd;

import java.util.List;

/**
 * 按顺序执行一组命令（组合原语，内部实现）。
 * <p>
 * 存在的理由：{@code <setup>} / {@code <steady>} 两段、以及 {@code <repeat>} 的内部
 * 都需要"一个命令代表一串命令"。有了它，{@link CommandScenario} 与 {@link RepeatCommand}
 * 都只需要持有 {@code List<Command>}，不必各写一遍遍历。
 *
 * <h2>并发约定</h2>
 * 无状态：只持有不可变的命令列表，执行时不做任何写入。
 */
final class SequenceCommand implements Command {

    private final String label;
    private final List<Command> commands;

    SequenceCommand(String label, List<Command> commands) {
        this.label = label;
        this.commands = List.copyOf(commands);
    }

    @Override
    public void execute(CommandContext ctx) throws Exception {
        for (Command command : commands) {
            command.execute(ctx);
        }
    }

    @Override
    public String describe() {
        return commands.isEmpty() ? label : label + "（" + commands.size() + " 步）";
    }

    @Override
    public List<String> commands() {
        return commands.stream().flatMap(command -> command.commands().stream()).toList();
    }
}
