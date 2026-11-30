package com.zyd.game.windowbench.fleet.cmd;

import java.util.List;

/**
 * 一个可执行的<b>原语</b>（命令模式里的 Command）。
 *
 * <h2>这个接口解决什么问题</h2>
 * 虚拟玩家脚本之间的差异只在"步骤怎么排"，而每个步骤本身只有少数几种形态：
 * 发一条请求、轮询等某个状态、重复若干次、按顺序执行一组。把这几种形态做成
 * {@link Command} 的实现之后，编排层（{@link PlayerScriptXml}）只需要把 XML 元素
 * 映射成命令对象 —— <b>加一个新原语 = 加一个实现 + 一行注册</b>，不用改执行器、
 * 不用重新编译业务代码。
 *
 * <h2>与 {@code scenario} 包里那个 {@code Step} 的区别</h2>
 * {@code com.zyd.game.windowbench.scenario} 编排的是<b>基准运行</b>
 * （{@code <run command="sweep">}、fork 独立 JVM、逐窗口扫描），它的执行单位是"一次基准"；
 * 本包编排的是<b>一个虚拟玩家在游戏里干什么</b>，执行单位是"一条协议请求"。
 * 两者层次不同、生命周期不同（前者一次跑几秒到几分钟，后者每个玩家每轮都跑），
 * 所以刻意分成两套而不是硬写入一个模型 —— 硬塞的结果会是"某个字段只对其中一种有意义"。
 *
 * <h2>并发约定</h2>
 * 一个 {@link Command} 实例会被<b>多个玩家线程同时执行</b>（同一份编排被 N 个玩家共用），
 * 因此实现类<b>必须无状态</b>：所有"这一轮的状态"都放在 {@link CommandContext} 里，
 * 那才是每个玩家私有的。带可变字段的实现会在压测里表现为"玩家之间串数据"，
 * 而这种错误在报告上完全看不出来（只会看到数字对不上，且复现不了）。
 *
 * <h2>失败必须抛</h2>
 * 与 {@link com.zyd.game.windowbench.fleet.PlayerScript} 的约定一致：
 * 失败直接抛出去，由 {@code PlayerFleet} 统一分类计数。
 * 原语里吞掉异常会让承载量看起来虚高，是本工程明令禁止的。
 */
public interface Command {

    /**
     * 执行本命令。
     *
     * @param ctx 本玩家私有的执行上下文（会话对象、变量、轮次）
     * @throws Exception 任何失败都直接抛出
     */
    void execute(CommandContext ctx) throws Exception;

    /**
     * 人可读的一行描述，写进压测计划与报告。
     * <p>
     * 必须写出来："这一轮会发哪些 cmd"是数字能不能被解释的前提 ——
     * 只报吞吐而不说压了什么，读者无法判断这个数能不能和别的轮次比。
     */
    String describe();

    /**
     * 本命令（含子命令）会发出去的 cmd，按出现顺序。
     * <p>
     * 与 {@link #describe()} 分开是因为用途不同：{@code describe()} 给人看，
     * 这个方法给"计划里列出全部 cmd"用 —— 组合命令（顺序/重复）要递归收集，
     * 而它们的 {@code describe()} 只需要一句话。
     */
    List<String> commands();

    /**
     * 把一组命令按顺序拼成一个。
     * <p>
     * 放在接口上而不是某个实现类上：编排层与用例都只想说"按这个顺序跑"，
     * 不该被迫知道组合命令的类名。
     */
    static Command sequence(String label, List<Command> commands) {
        return new SequenceCommand(label, commands);
    }

    /** 什么都不做的空命令（例如某个段没写任何步骤）。 */
    static Command none() {
        return new SequenceCommand("(空)", List.of());
    }
}
