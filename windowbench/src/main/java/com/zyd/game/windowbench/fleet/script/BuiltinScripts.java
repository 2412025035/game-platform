package com.zyd.game.windowbench.fleet.script;

import com.zyd.game.windowbench.fleet.PlayerScript;
import com.zyd.game.windowbench.fleet.Scripts;

import java.util.List;

/**
 * <b>内置脚本的注册入口</b>：把这一包里的脚本装进 {@link Scripts} 注册表。
 *
 * <h2>脚本与它回答的问题</h2>
 * 内置脚本目前只有 {@code idle}：玩家登录后不操作，量长连接与在线状态的维持成本。
 * 具体业务脚本由使用方通过 {@link PlayerScript} 实现并调用 {@link Scripts#register} 注册，
 * 引擎、指标与报告不认识任何具体业务。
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
    private static final List<PlayerScript> ALL = List.of(new IdleScript());

    private BuiltinScripts() {
    }

    /**
     * 把全部内置脚本装进注册表。幂等：重复调用不会报错，也不会产生第二份实例。
     */
    public static void install() {
        ALL.forEach(Scripts::register);
    }
}
