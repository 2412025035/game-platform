package com.zyd.game.windowbench.fleet.cmd;

import com.zyd.game.windowbench.fleet.VirtualPlayer;
import com.zyd.game.windowbench.fleet.sworn.TeamNameGenerator;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一个虚拟玩家的<b>命令执行上下文</b>：会话对象 + 每玩家变量 + 轮次。
 *
 * <h2>定位</h2>
 * 内部实现（不是对外 API）。它是 {@link Command} 与 {@link VirtualPlayer} 之间的
 * 那一层"每玩家私有状态"：命令实例是共享的、无状态的，凡是"这一轮才知道"的东西
 * 都放在这里。
 *
 * <h2>并发约定</h2>
 * <b>每个玩家一个实例，且只被该玩家自己的线程访问</b>（{@code PlayerFleet} 里
 * 一个玩家一个虚拟线程），所以这里的 {@link LinkedHashMap} <b>不需要加锁</b>。
 * 这不是"忘了加锁"，而是刻意的：加锁会把"跨玩家串数据"这种缺陷藏起来，
 * 而那个缺陷的表现恰好就是"数字对不上且复现不了"。
 * 共享部分（{@link CommandScenario} 里"玩家到上下文"的映射）由并发容器单独承担。
 *
 * <h2>变量</h2>
 * 两类变量，解析顺序是"先本玩家变量，后内置变量"：
 * <ul>
 *   <li><b>本玩家变量</b> —— 由 {@code store} 属性从响应里取出来（例如小队 id），
 *       或由用例显式 {@link #put}。同名时它<b>覆盖</b>内置变量；</li>
 *   <li><b>内置变量</b> —— {@link #variable} 里列出的那些，随账号与轮次变化。</li>
 * </ul>
 * 覆盖顺序这样定是为了"后写的赢"：如果内置变量优先，脚本作者一旦写出与内置同名的
 * 变量就会静默失效（值被悄悄换掉），那是很难查的一类问题。
 */
public final class CommandContext {

    /** 全部内置变量名（错误信息与文档用）。{@code teamName:N} 是带参数形式，故单列。 */
    static final List<String> BUILTIN_NAMES = List.of(
            "account", "index", "group", "role", "zoneId", "round", "teamName", "teamName:N");

    private final VirtualPlayer player;
    private final int groupSize;
    private final Rendezvous rendezvous;
    private final Map<String, String> variables = new LinkedHashMap<>();
    private long completedRounds;

    /**
     * @param player     本上下文所属的玩家会话对象
     * @param groupSize  多玩家交互的分组大小（{@code >= 1}；1 表示"每人一组、没有队友"）
     * @param rendezvous 跨玩家会合点（全场景共享的那一个实例）
     */
    public CommandContext(VirtualPlayer player, int groupSize, Rendezvous rendezvous) {
        if (groupSize < 1) {
            throw new IllegalArgumentException("分组大小必须 >= 1，实际 " + groupSize);
        }
        this.player = player;
        this.groupSize = groupSize;
        this.rendezvous = rendezvous;
    }

    /** 本上下文所属的玩家。 */
    public VirtualPlayer player() {
        return player;
    }

    /** 舰队内的序号（0 起）。 */
    public int index() {
        return player.index();
    }

    /**
     * 组号：{@code index / groupSize}。
     * <p>
     * 用它当会合点的 {@code key}，就是"同组的人互相会合" —— 确定性配对，
     * 见 {@link Rendezvous} 里两种模型的取舍。
     */
    public int group() {
        return player.index() / groupSize;
    }

    /**
     * 角色：组内第一个人是 {@code leader}，其余是 {@code member}。
     * <p>
     * 为什么由序号算而不是配置：序号是确定的，所以同一份编排跑两遍角色分配完全一样。
     * 若角色是"谁先登录谁当队长"这类运行期决定，那么每跑一遍的负载形态都不同，
     * 两份数字就不可比了。
     */
    public String role() {
        return player.index() % groupSize == 0 ? "leader" : "member";
    }

    /** 跨玩家会合点（全场景共享）。 */
    public Rendezvous rendezvous() {
        return rendezvous;
    }

    /** 已经跑完的轮数（{@link #beginRound()} 之后的值 = 正在跑第几轮，从 1 起）。 */
    public long completedRounds() {
        return completedRounds;
    }

    /** 进入新的一轮。由 {@link CommandScenario#run} 调用。 */
    public void beginRound() {
        completedRounds++;
    }

    /** 显式写入一个变量（同名覆盖）。 */
    public void put(String name, String value) {
        variables.put(name, value);
    }

    /** 当前已设置的本玩家变量（用于报错信息里列出"你能用什么"）。 */
    public Map<String, String> variables() {
        return Map.copyOf(variables);
    }

    /**
     * 取一个变量的值：先查本玩家变量，再查内置变量。
     *
     * @throws IllegalArgumentException 名字不存在（错误里列出全部可用名字，
     *                                  避免让人对着一个 {@code ${...}} 猜）
     */
    public String variable(String name) {
        String local = variables.get(name);
        if (local != null) {
            return local;
        }
        return builtin(name);
    }

    /**
     * 内置变量。这里的每一项都是"脚本作者改不动、但必须能用"的东西。
     */
    private String builtin(String name) {
        if ("account".equals(name)) {
            return player.account();
        }
        if ("index".equals(name)) {
            return String.valueOf(player.index());
        }
        if ("group".equals(name)) {
            return String.valueOf(group());
        }
        if ("role".equals(name)) {
            return role();
        }
        if ("zoneId".equals(name)) {
            return String.valueOf(player.zoneId());
        }
        if ("round".equals(name)) {
            return String.valueOf(completedRounds);
        }
        if ("teamName".equals(name)) {
            return TeamNameGenerator.teamNameOf(player.account(), 0);
        }
        // teamName:N —— 第 N 个候选队名（N >= 1）。
        // 存在的理由：服务端有两条队名检查（本服屏蔽词库 50005、微信文本检查 113），
        // 换名重试是唯一稳的做法（见 SwornTeamOps#createTeam）。想自己发 80_2 的脚本
        // 需要能在重试时换名字，否则"名字撞词库"就无解了。
        if (name.startsWith("teamName:")) {
            String raw = name.substring("teamName:".length()).trim();
            try {
                return TeamNameGenerator.teamNameOf(player.account(), Integer.parseInt(raw));
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(
                        "内置变量 teamName: 后面必须是整数盐，实际是 '" + raw + "'", e);
            }
        }
        throw new IllegalArgumentException("没有名为 '" + name + "' 的变量；可用内置变量: "
                + String.join(", ", BUILTIN_NAMES)
                + "；本玩家已设置的变量: "
                + (variables.isEmpty() ? "(无)" : String.join(", ", variables.keySet())));
    }

    /**
     * 把模板里的 {@code ${name}} 全部替换成变量值。
     * <p>
     * 没有 {@code ${}} 的字符串原样返回（不复制）。未闭合的 {@code ${}} 直接报错而不是
     * 原样留着 —— 后者会让一个拼错的占位符被当成普通文本发给服务端，
     * 现象是"服务端说这个队名/参数不合法"，而真正的原因在脚本里。
     */
    public String resolve(String template) {
        if (template == null || template.indexOf("${") < 0) {
            return template;
        }
        StringBuilder out = new StringBuilder(template.length() + 16);
        int cursor = 0;
        while (true) {
            int start = template.indexOf("${", cursor);
            if (start < 0) {
                out.append(template, cursor, template.length());
                return out.toString();
            }
            int end = template.indexOf('}', start + 2);
            if (end < 0) {
                throw new IllegalArgumentException(
                        "变量占位符没有闭合的 '}': " + template.substring(start));
            }
            out.append(template, cursor, start);
            out.append(variable(template.substring(start + 2, end).trim()));
            cursor = end + 1;
        }
    }
}
