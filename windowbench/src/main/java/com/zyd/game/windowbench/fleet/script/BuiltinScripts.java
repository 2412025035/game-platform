package com.zyd.game.windowbench.fleet.script;

import com.zyd.game.windowbench.fleet.PlayerScript;
import com.zyd.game.windowbench.fleet.Scripts;

import java.util.List;

/**
 * <b>内置脚本的注册入口</b>：把这一包里的脚本装进 {@link Scripts} 注册表。
 *
 * <h2>脚本与它回答的问题</h2>
 * 每个脚本对应一个"要回答的问题"，不是一个随手拼的消息序列：
 * <table border="1">
 *   <caption>内置脚本目录</caption>
 *   <tr><th>脚本</th><th>实现</th><th>回答的问题</th></tr>
 *   <tr><td>{@code idle}</td><td>{@link IdleScript}</td>
 *       <td>玩家在线但不操作，能挂多少人？（长连接本身的开销）</td></tr>
 *   <tr><td>{@code sworn-info}</td><td>{@link SwornInfoScript}</td>
 *       <td>只反复拉一次轻读，能把这条读路径压到多少 QPS？</td></tr>
 *   <tr><td>{@code sworn-read}</td><td>{@link SwornReadScript}</td>
 *       <td>玩家持续在结义界面操作，整服能扛多少？（含重读）</td></tr>
 *   <tr><td>{@code sworn-ready}</td><td>{@link SwornReadyScript}</td>
 *       <td>同上，但账号由压测端养成 —— 用来和上一行对比"前提不同会不会改变结论"</td></tr>
 *   <tr><td>{@code sworn-write}</td><td>{@link SwornWriteScript}</td>
 *       <td>写型负载：建队/退队循环 + 每人一次的商店与任务，能扛多少？</td></tr>
 * </table>
 *
 * <h2>为什么注册要单独一个入口，而不是静态常量</h2>
 * 脚本住在 {@code fleet.script}，注册表 {@link Scripts} 住在 {@code fleet} ——
 * 依赖方向是单向的（{@code fleet.script} → {@code fleet}），所以引擎侧
 * （{@code FleetConfig} / {@code PlayerFleet}）<b>不认识任何具体脚本</b>。
 * 代价是"装脚本"这件事必须有人显式做一次，于是有了 {@link #install()}：
 * {@code FleetMain} 与用到内置脚本的用例各调一次。
 * <p>
 * ⚠ <b>忘了调的表现</b>是 {@code script 不存在: 'idle'，可用: （空）} —— 看到这个先查这里。
 *
 * <h2>并发约定</h2>
 * {@link #install()} 只在启动阶段（压测开始之前）被调用；内部脚本实例是<b>无状态</b>的，
 * 可以被全部玩家线程共享。重复调用是安全的（注册的是同一批实例，
 * {@link Scripts#register} 对"同一个实例重复注册"不报错）。
 */
public final class BuiltinScripts {

    /**
     * 全部内置脚本。实例在这里<b>只造一次</b>：{@link Scripts#register} 把
     * "同名不同实例"当成错误（防静默覆盖），所以每次 install 都 new 一批会让
     * 第二次调用直接抛"脚本名重复"。
     */
    private static final List<PlayerScript> ALL = List.of(
            new IdleScript(),
            new SwornInfoScript(),
            new SwornReadScript(),
            new SwornReadyScript(),
            new SwornWriteScript());

    private BuiltinScripts() {
    }

    /**
     * 把全部内置脚本装进注册表。幂等：重复调用不会报错，也不会产生第二份实例。
     */
    public static void install() {
        ALL.forEach(Scripts::register);
    }
}
