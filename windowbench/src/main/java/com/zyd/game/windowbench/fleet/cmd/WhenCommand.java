package com.zyd.game.windowbench.fleet.cmd;

import java.util.List;
import java.util.Set;

/**
 * 组合原语 {@code <when role="leader">…</when>}：<b>角色守卫</b>，子命令只在匹配的角色上执行。
 *
 * <h2>为什么需要它</h2>
 * 多玩家交互的双方做的是<b>不同</b>的事：队长要建队、发布队号、同意申请；队员要取队号、申请加入。
 * 没有守卫的话，只有两条路，两条都不好：
 * <ul>
 *   <li>写两个脚本 —— 而 {@code PlayerFleet} 只接受一个脚本名，得改舰队按玩家挑脚本，
 *       于是"这一轮压的是什么"在报告里就说不清了；</li>
 *   <li>在一个脚本里靠"请求被拒就算了"混过去 —— 那会让每个玩家都发一半注定失败的请求，
 *       业务成功率被自己压低，报告上看起来像服务端有问题。</li>
 * </ul>
 * 守卫让"角色"成为编排层的一等概念：谁做什么在 XML 里一眼可见，报告里也照实打出来。
 *
 * <h2>角色是怎么定的</h2>
 * 由序号推出（见 {@link CommandContext#role()}）：组内第一个人是 {@code leader}，
 * 其余是 {@code member}。确定性的角色分配是"同一份编排跑两遍配对完全一样"的前提。
 *
 * <h2>并发约定</h2>
 * 无状态：只持有不可变的目标角色与子命令列表，执行时不做任何写入。
 */
final class WhenCommand implements Command {

    private static final String OWNER = "<when>";
    private static final Set<String> KNOWN = Set.of("role");

    /** 目前支持的角色。留成常量是为了让"不认识的角色"报错时能列出可用项。 */
    private static final List<String> ROLES = List.of("leader", "member");

    private final String role;
    private final List<Command> body;

    WhenCommand(CommandRegistry registry, Node node) {
        Attrs.rejectUnknown(node.attributes(), OWNER, KNOWN);
        this.role = Attrs.require(node.attributes(), "role", OWNER).toLowerCase(java.util.Locale.ROOT);
        if (!ROLES.contains(role)) {
            // 静默不匹配的后果特别隐蔽：那一整段命令<b>一条都不会发</b>，
            // 而报告上只表现为"请求数比预期少"—— 看起来像脚本写漏了，实际是角色名写错。
            throw new IllegalArgumentException(OWNER + " 的 role 只接受 " + ROLES
                    + "，实际是 '" + role + "'");
        }
        if (node.children().isEmpty()) {
            throw new IllegalArgumentException(OWNER + " 里面没有任何命令，守卫一个空段没有意义");
        }
        this.body = node.children().stream().map(registry::create).toList();
    }

    @Override
    public void execute(CommandContext ctx) throws Exception {
        if (!role.equals(ctx.role())) {
            return;
        }
        for (Command command : body) {
            command.execute(ctx);
        }
    }

    @Override
    public String describe() {
        String inner = body.stream().map(Command::describe)
                .reduce((left, right) -> left + " → " + right).orElse("");
        return "角色=" + role + " 时[" + inner + "]";
    }

    @Override
    public List<String> commands() {
        // 守卫内的 cmd 仍然要进计划：它们确实会被发出去（由那一半玩家发），
        // 报告里"这一轮涉及哪些 cmd"少了它们就会误导读者以为压的是别的路径。
        return body.stream().flatMap(command -> command.commands().stream()).toList();
    }
}
