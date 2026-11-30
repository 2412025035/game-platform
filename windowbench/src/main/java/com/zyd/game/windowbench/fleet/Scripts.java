package com.zyd.game.windowbench.fleet;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>脚本注册表</b>：按名字取脚本、列出全部脚本。本类<b>只有表</b>，不含任何业务逻辑，
 * 也不认识任何具体脚本 —— 内置脚本在 {@code fleet.script.BuiltinScripts} 里，
 * 由它调用 {@link #register} 装进来。
 *
 * <h2>为什么注册表与脚本分在两个包</h2>
 * 依赖方向必须是单向的：{@code fleet.script} → {@code fleet}（脚本实现
 * {@link PlayerScript}、用 {@link VirtualPlayer} 发请求），反向一条都不能有。
 * 否则引擎侧会"认识某个具体业务"，改一个脚本就要动引擎。
 * 断环的办法是把注册表留在 {@code fleet}（引擎只认名字），把脚本放到 {@code fleet.script}。
 * <p>
 * ⚠ 因此本类<b>不能</b>出现 {@code Scripts.IDLE} 这类指向具体脚本的常量：
 * 那种常量会让 {@code fleet} 反过来引用 {@code fleet.script}，环就回来了。
 * 需要具体脚本请用 {@code Scripts.byName("idle")}。
 *
 * <h2>怎么加脚本</h2>
 * 业务模块自己实现 {@link PlayerScript} 后调 {@link #register} 注册即可 ——
 * 不需要改本类，业务侧改了协议自己跟着改。内置脚本走
 * {@code fleet.script.BuiltinScripts.install()}；XML 编排走
 * {@code fleet.cmd.CommandScenario}（见 {@code FleetMain#registerScenario}）。
 * <p>
 * 注意：{@code fleet.cmd} 的 XML 编排也注册进这里，所以 {@code --list-scripts}
 * 会把编排脚本一起列出来 —— 这是刻意的，报告与计划都按名字取脚本。
 *
 * <h2>登录不在这里</h2>
 * 登录由 {@link PlayerFleet} 统一执行并单独统计（登录延迟与业务延迟混在一起会互相掩盖）。
 * 要压"登录吞吐"用舰队的连接更替模式，而不是把登录写入脚本。
 *
 * <h2>文档上也别反向引用</h2>
 * 包依赖是单向的：{@code fleet} 是最底层（引擎只认名字），上面依次是
 * {@code fleet.sworn} / {@code fleet.script} / {@code fleet.cmd}。
 * <b>下层不得指向上层</b>，编译层面靠"不写反向引用"保证，文档层面靠
 * "不用 Javadoc 的 link 标签、改写成代码字面量"保证：跨包且未导入的 link 会被 doclint
 * 直接报成 error（本仓库的判据是"doclint 输出 0 行"），而把上层类写成全限定名的 link
 * 虽然能让 doclint 通过，却等于把反向依赖写进了文档 —— 同样不要做。
 *
 * <h2>并发约定</h2>
 * 注册表用显式 {@link ReentrantLock} 保护（遵循模块禁用 {@code synchronized} 约定）。
 * {@link #byName} / {@link #names} / {@link #catalog} 会在报告渲染时被主线程调用，
 * 而 {@code register} 只在启动阶段被调用 —— 所以不存在"压测中改表"的情形。
 */
public final class Scripts {

    private static final Map<String, PlayerScript> REGISTRY = new LinkedHashMap<>();
    private static final ReentrantLock LOCK = new ReentrantLock();

    private Scripts() {
    }

    /**
     * 注册一个脚本。重名会直接报错 —— 静默覆盖会让"我明明改了脚本"变成一场空排查。
     * <p>
     * 同一个实例重复注册是<b>允许</b>的（返回原实例）：这是 {@code BuiltinScripts.install()}
     * 能幂等调用的前提；只有"同名但不同实例"才算冲突。
     */
    public static PlayerScript register(PlayerScript script) {
        LOCK.lock();
        try {
            PlayerScript previous = REGISTRY.putIfAbsent(script.name(), script);
            if (previous != null && previous != script) {
                throw new IllegalStateException("脚本名重复: " + script.name());
            }
            return script;
        } finally {
            LOCK.unlock();
        }
    }

    /**
     * 按名字取脚本。
     *
     * @throws IllegalArgumentException 名字不存在（错误里列出可用名字，避免让人去猜）
     */
    public static PlayerScript byName(String name) {
        LOCK.lock();
        try {
            PlayerScript script = REGISTRY.get(name);
            if (script == null) {
                throw new IllegalArgumentException("没有名为 '" + name + "' 的脚本；可用: " + String.join(", ", names()));
            }
            return script;
        } finally {
            LOCK.unlock();
        }
    }

    public static Set<String> names() {
        LOCK.lock();
        try {
            return new LinkedHashSet<>(REGISTRY.keySet());
        } finally {
            LOCK.unlock();
        }
    }

    /**
     * 列出全部脚本（名字 + 用途），给命令行与报告用。
     */
    public static Map<String, String> catalog() {
        LOCK.lock();
        try {
            Map<String, String> out = new LinkedHashMap<>();
            REGISTRY.forEach((name, script) -> out.put(name, script.description()));
            return out;
        } finally {
            LOCK.unlock();
        }
    }
}