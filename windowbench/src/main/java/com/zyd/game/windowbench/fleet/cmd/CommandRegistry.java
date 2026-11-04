package com.zyd.game.windowbench.fleet.cmd;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 原语注册表：把编排树里的标签名分派成 {@link Command} 实例。
 *
 * <h2>为什么用注册表而不是 {@code switch}</h2>
 * 目的是"<b>加原语不改执行器</b>"：新原语只需要写一个 {@link Command} 实现，
 * 再 {@link #register} 一行。若用 {@code switch (node.name())}，每加一个原语都要改
 * 分派处，于是"业务原语"和"组合原语"就会被迫堆在同一个文件里，
 * 而这个文件会随着模块数增长（Sworn、商店、任务、战斗……）。
 *
 * <h2>未知名字必须报错，且列出可用项</h2>
 * 拼错一个原语名（{@code <sned/>}）在静默忽略时表现为"这一条请求没发出去"，
 * 而报告上看不出少了什么 —— 数字只是偏低一点。所以这里直接抛错，
 * 并把当前<b>已注册</b>的全部名字打出来（而不是打一份硬编码的清单：
 * 那份清单必然会与注册表漂移，然后把人引到不存在的原语上）。
 *
 * <h2>并发约定</h2>
 * {@link #register} 用 {@link java.util.concurrent.locks.ReentrantLock} 而不是
 * {@code synchronized}（本模块禁止 {@code synchronized}），并且注册只发生在
 * 启动阶段（构造编排时）；{@link #create} 的读取路径不持锁 ——
 * 命令实例在压测期间只被读取，注册表不再变化。这个"只写一次"的前提是
 * {@link #seal()} 之外不再注册，而 {@code seal()} 之后注册会直接抛错。
 */
public final class CommandRegistry {

    /**
     * 从编排节点造一个命令。
     * <p>
     * 传入 {@code registry} 是为了让组合原语（{@code repeat}）能递归构造子命令 ——
     * 否则它得自己知道"还有哪些原语存在"，那就等于把注册表抄了第二份。
     */
    @FunctionalInterface
    public interface Factory {
        Command create(CommandRegistry registry, Node node);
    }

    private final Map<String, Factory> factories = new LinkedHashMap<>();
    private final Map<String, String> summaries = new LinkedHashMap<>();
    private final java.util.concurrent.locks.ReentrantLock lock =
            new java.util.concurrent.locks.ReentrantLock();
    private boolean sealed;

    /**
     * 全部内置原语：通用协议原语 + 各业务模块原语。
     * <p>
     * 业务模块原语按模块各自一个类（例如 {@link SwornCommands}），在这里汇总注册 ——
     * 加一个新模块 = 加一个类 + 这里一行。
     */
    public static CommandRegistry builtin() {
        CommandRegistry registry = new CommandRegistry();
        registry.register("send", "发一条协议请求（可校验返回码、可有界重试、可存变量）", SendCommand::new);
        registry.register("repeat", "把子命令重复 N 次", RepeatCommand::new);
        registry.register("sleep", "等待若干毫秒（只用于等协议可见性）", SleepCommand::new);
        registry.register("when", "角色守卫：子命令只在匹配的角色上执行（多玩家交互用）", WhenCommand::new);
        registry.register("publish", "把值放进跨玩家会合点，供同组的另一个玩家取用", PublishCommand::new);
        registry.register("take", "从跨玩家会合点取值（有界等待），放进本玩家变量", TakeCommand::new);
        SwornCommands.register(registry);
        return registry;
    }

    /**
     * 注册一个原语。
     *
     * @param name    标签名（XML 里就用它）
     * @param summary 一行说明（未知名字报错时一起打出来）
     */
    public CommandRegistry register(String name, String summary, Factory factory) {
        lock.lock();
        try {
            if (sealed) {
                throw new IllegalStateException("注册表已封口，不能再注册原语: " + name);
            }
            if (factories.putIfAbsent(name, factory) != null) {
                // 重名直接报错：静默覆盖会让"我明明改了原语"变成一场空排查
                // （与 Scripts.register 同一口径）。
                throw new IllegalStateException("原语名重复: " + name);
            }
            summaries.put(name, summary);
            return this;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 封口：之后不再接受注册。
     * <p>
     * 存在的意义是把"启动阶段注册"这个前提变成可检查的事实：{@link #create} 的读取路径
     * 不持锁，靠的就是"注册已结束"。没有这一条时，往一个已经在跑的压测里注册原语
     * 会踩到 {@link LinkedHashMap} 的非线程安全写入 —— 而那是最难复现的一类问题。
     */
    public CommandRegistry seal() {
        lock.lock();
        try {
            sealed = true;
            return this;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 按节点名造命令。
     *
     * @throws IllegalArgumentException 名字没注册过（错误里列出全部已注册的名字与说明）
     */
    public Command create(Node node) {
        Factory factory = factories.get(node.name());
        if (factory == null) {
            throw new IllegalArgumentException("不认识的编排元素 <" + node.name() + ">；可用原语:"
                    + System.lineSeparator() + catalogText());
        }
        return factory.create(this, node);
    }

    /** 已注册的原语名（顺序 = 注册顺序）。 */
    public Set<String> names() {
        return java.util.Collections.unmodifiableSet(new LinkedHashSet<>(factories.keySet()));
    }

    /** 名字到一行说明的映射（{@code --list-commands} 与报错用，顺序 = 注册顺序）。 */
    public Map<String, String> catalog() {
        return java.util.Collections.unmodifiableMap(new LinkedHashMap<>(summaries));
    }

    /** 多行文本形式的名字+说明，便于塞进异常消息。 */
    public String catalogText() {
        StringBuilder out = new StringBuilder();
        new TreeSet<>(factories.keySet()).forEach(name ->
                out.append("  ").append(String.format("%-18s", name))
                        .append(summaries.getOrDefault(name, "")).append(System.lineSeparator()));
        return out.toString();
    }
}
