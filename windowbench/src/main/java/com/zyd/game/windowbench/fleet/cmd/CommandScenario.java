package com.zyd.game.windowbench.fleet.cmd;

import com.zyd.game.windowbench.fleet.PlayerScript;
import com.zyd.game.windowbench.fleet.RendezvousReporter;
import com.zyd.game.windowbench.fleet.RendezvousStat;
import com.zyd.game.windowbench.fleet.VirtualPlayer;

import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 用原语编排出来的玩家脚本（{@link PlayerScript} 的实现）。
 *
 * <h2>两段结构：{@code <setup>} 与 {@code <steady>}</h2>
 * 这两段对应 {@link PlayerScript} 的两个钩子，语义<b>必须</b>分清：
 * <ul>
 *   <li>{@code <setup>} → {@link PlayerScript#onLoggedIn}：登录后、进循环前<b>只跑一次</b>。
 *       放"每个玩家一次"的前提动作（建队、后门养成）—— 那些动作第二次做会被服务端拒绝；</li>
 *   <li>{@code <steady>} → {@link PlayerScript#run}：<b>每轮都跑</b>，是真正被计量的负载。</li>
 * </ul>
 * 把一次性动作写进 {@code <steady>} 的后果是"压测第一轮就大面积失败"，而报告会显示
 * 一堆业务拒绝 —— 看起来像服务端坏了。所以两段在加载期就分开，不允许混写。
 *
 * <h2>多玩家交互</h2>
 * {@code <group size="N"/>} 声明分组，玩家按序号分组，组内第一个人是 {@code leader}、
 * 其余是 {@code member}（见 {@link CommandContext#role()}）。
 * 跨玩家的信息流只能走 {@link #rendezvous()} 这一个出口，于是"谁在等谁"是可计数的
 * （{@link #rendezvousStats()}），报告能把它与"服务端撑不住"分开。
 *
 * <h2>并发约定</h2>
 * 本对象被<b>全部玩家线程共享</b>（{@link Command} 列表与名字不可变，可安全共享）；
 * 每玩家的状态放在 {@link #contexts} 里 —— 用 {@link ConcurrentHashMap} 承担并发，
 * 而每个 {@link CommandContext} 只被它自己的玩家线程访问（见那里的说明）。
 * <p>
 * 键用 {@link VirtualPlayer} 的<b>身份</b>（该类没有重写 {@code equals}，所以就是引用相等）：
 * 这正是要的语义 —— 同一个账号在同一轮里只有一个会话对象，而不同玩家绝不能共享变量。
 * 若将来有人给 {@code VirtualPlayer} 加上按账号的 {@code equals}，这里会静默变成
 * "同账号共享上下文"，所以那一处改动必须同时改这里（这也是把它写成
 * {@link ConcurrentHashMap} 而不是按账号索引的 {@code Map} 的原因）。
 */
public final class CommandScenario implements PlayerScript, RendezvousReporter {

    private final String name;
    private final Path source;
    private final String summary;
    private final int groupSize;
    private final List<Command> setup;
    private final List<Command> steady;
    private final Rendezvous rendezvous = new Rendezvous();
    private final ConcurrentHashMap<VirtualPlayer, CommandContext> contexts = new ConcurrentHashMap<>();

    /**
     * 本轮"分组不整齐"的提示；{@code null} = 分组整齐。
     * <p>
     * 只在 {@link #onRunStarted} 里写、在计划渲染时读，而 {@code PlayerFleet} 在渲染前
     * 已经等到了线程池收尾，所以不需要 volatile。
     */
    private String groupNote;

    CommandScenario(String name, Path source, String summary, int groupSize,
                    List<Command> setup, List<Command> steady) {
        this.name = name;
        this.source = source;
        this.summary = summary;
        this.groupSize = groupSize;
        this.setup = List.copyOf(setup);
        this.steady = List.copyOf(steady);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String description() {
        return summary + "（XML 编排"
                + (source == null ? "，内联" : "：" + source)
                + "；上场 " + setup.size() + " 步，稳态 " + steady.size() + " 步，"
                + "cmd " + String.join("/", allCommands())
                + (groupSize > 1 ? "；每 " + groupSize + " 人一组" : "")
                + "）";
    }

    /**
     * 一轮开始：重置会合点计数，并检查分组是否整齐。
     * <p>
     * 为什么必须重置：{@code --sweep} 用同一份编排跑多个档位，而编排对象是同一个实例。
     * 不重置就会把三档的数累加（报告上"发布 90"其实每档只有 30）——
     * 这属于"报告与事实不一致"，比数字缺失更危险。
     */
    @Override
    public void onRunStarted(int totalPlayers) {
        rendezvous.resetCounters();
        if (groupSize <= 1) {
            groupNote = null;
            return;
        }
        int remainder = totalPlayers % groupSize;
        // 不完整的组不算错（101 个玩家配 50 对 + 1 个落单的队长是合理的），
        // 但它会让"发布数"比"取走数"多 —— 不说清就会被读成"有玩家掉队"。
        groupNote = remainder == 0 ? null
                : "最后一个组不完整：共 " + (totalPlayers / groupSize) + " 个完整组，另有 "
                + remainder + " 个玩家没有队友，它发布的队号不会被取走。"
                + "要整齐请把玩家数取成 " + groupSize + " 的整数倍（当前 " + totalPlayers + "）";
    }

    @Override
    public void onLoggedIn(VirtualPlayer player) throws Exception {
        CommandContext ctx = contextOf(player);
        for (Command command : setup) {
            command.execute(ctx);
        }
    }

    @Override
    public void run(VirtualPlayer player) throws Exception {
        CommandContext ctx = contextOf(player);
        // 先记轮次再跑：${round} 在<b>这一轮</b>里应该是 1、2、3…，
        // 放在循环之后会差一轮，而"差一轮"在报告里只表现为某个变量偶尔不对。
        ctx.beginRound();
        for (Command command : steady) {
            command.execute(ctx);
        }
    }

    @Override
    public List<RendezvousStat> rendezvousStats() {
        return rendezvous.stats();
    }

    /** 场景文件路径（null 表示由代码内联构造）。 */
    public Path source() {
        return source;
    }

    /** 分组大小（1 = 不分组，每个玩家各自一组）。 */
    public int groupSize() {
        return groupSize;
    }

    /** 跨玩家会合点（用例与诊断用）。 */
    public Rendezvous rendezvous() {
        return rendezvous;
    }

    /** 上场段（每玩家一次）的命令。 */
    public List<Command> setupCommands() {
        return setup;
    }

    /** 稳态段（每轮）的命令。 */
    public List<Command> steadyCommands() {
        return steady;
    }

    /**
     * 本场景会发出的全部 cmd（去重、按出现顺序）。
     * <p>
     * 去重是有意的：报告里这一行的用途是"这一轮压了哪些命令"，
     * 同一个 {@code 80_0} 出现五次只会让那一行读不下去。
     */
    public Set<String> allCommands() {
        Set<String> out = new LinkedHashSet<>();
        setup.forEach(command -> out.addAll(command.commands()));
        steady.forEach(command -> out.addAll(command.commands()));
        return out;
    }

    /**
     * 多行明细（压测计划里用）。
     * <p>
     * 与 {@link #description()} 分开：那一行要能写入报告的对齐列，必须是单行；
     * 这里要的是"逐步可读"。两者都留着，是为了让"计划里写了什么"与
     * "报告里一句话说了什么"不会因为迁就排版而丢掉信息。
     */
    public String detail() {
        StringBuilder out = new StringBuilder();
        out.append("编排文件    : ").append(source == null ? "(内联)" : source).append('\n');
        if (groupSize > 1) {
            out.append("分组        : 每 ").append(groupSize).append(" 人一组，组内第 1 人是 leader、")
                    .append("其余是 member（按序号确定，可复现）").append('\n');
            if (groupNote != null) {
                out.append("              ⚠ ").append(groupNote).append('\n');
            }
        }
        out.append("上场步骤    : ").append(render(setup)).append('\n');
        out.append("稳态步骤    : ").append(render(steady)).append('\n');
        out.append("稳态涉及 cmd: ").append(String.join(", ", allCommands())).append('\n');
        return out.toString();
    }

    private static String render(List<Command> commands) {
        if (commands.isEmpty()) {
            return "(无)";
        }
        return commands.stream().map(Command::describe)
                .reduce((left, right) -> left + " → " + right).orElse("(无)");
    }

    /**
     * 取（必要时建）本玩家的上下文。
     * <p>
     * 用 {@code computeIfAbsent} 而不是"先 get 再 put"：后者在同一个玩家上只会被
     * 自己的线程调用，看似安全，但一旦将来有人把 {@code onLoggedIn} 与 {@code run}
     * 放到不同线程，就会变成"建了两个上下文，变量各写各的" ——
     * 现象是"变量偶尔是空值"，最难查的一类。
     */
    private CommandContext contextOf(VirtualPlayer player) {
        return contexts.computeIfAbsent(player,
                key -> new CommandContext(key, groupSize, rendezvous));
    }
}
