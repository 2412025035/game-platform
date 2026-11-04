package com.zyd.game.windowbench.fleet.cmd;

import java.util.List;
import java.util.Set;

/**
 * 组合原语 {@code <repeat times="N">}：把子命令重复 N 次。
 *
 * <h2>为什么需要它</h2>
 * "连续发 N 条轻请求"是提高请求密度的唯一手段（对<b>串行</b>客户端来说，把整轮重复
 * 两遍只会把 Σ 延迟翻倍、把轮数减半，密度不变）。没有这个原语，脚本作者只能把同一段
 * XML 抄 N 遍 —— 抄 10 遍之后改一处就会漏改其余 9 处，而漏改的表现是
 * "这一轮压的东西和报告里写的不一样"。
 *
 * <h2>为什么 {@code times} 在加载期校验而不是执行期</h2>
 * {@code times="0"} 是合法且有用的（临时关掉一段压测），但 {@code times="-1"} 是写错了。
 * 执行期判断会让后者变成"什么都没发生"，静默少压一段。
 *
 * <h2>并发约定</h2>
 * 无状态：只持有不可变的子命令列表。
 */
final class RepeatCommand implements Command {

    private static final String OWNER = "<repeat>";
    private static final Set<String> KNOWN = Set.of("times");

    private final int times;
    private final List<Command> body;

    RepeatCommand(CommandRegistry registry, Node node) {
        Attrs.rejectUnknown(node.attributes(), OWNER, KNOWN);
        this.times = Attrs.intOf(node.attributes(), "times", -1);
        if (times < 0) {
            throw new IllegalArgumentException(OWNER + " 必须给非负的 times（缺省或负数都算写错："
                    + "缺省会让这一段被静默跳过）");
        }
        if (node.children().isEmpty()) {
            throw new IllegalArgumentException(OWNER + " 里面没有任何命令，重复它是空操作（写错了吧）");
        }
        this.body = node.children().stream().map(registry::create).toList();
    }

    @Override
    public void execute(CommandContext ctx) throws Exception {
        for (int i = 0; i < times; i++) {
            for (Command command : body) {
                command.execute(ctx);
            }
        }
    }

    @Override
    public String describe() {
        String inner = body.stream().map(Command::describe).reduce((a, b) -> a + " → " + b).orElse("");
        return "重复 " + times + " 次[" + inner + "]";
    }

    @Override
    public List<String> commands() {
        return body.stream().flatMap(command -> command.commands().stream()).toList();
    }
}
