/**
 * 内置玩家脚本：{@code idle} / {@code sworn-info} / {@code sworn-read} / {@code sworn-ready} /
 * {@code sworn-write}，由 {@link com.zyd.game.windowbench.fleet.script.BuiltinScripts} 统一注册。
 *
 * <h2>定位</h2>
 * <p>
 * 脚本是 {@code fleet.PlayerScript} 的实现，按名字被配置引用（{@code <script name="sworn-read"/>}）。
 * 本包只放「开箱就能跑」的脚本；一次性实验脚本不该进来 —— 它们该写成用例，
 * 或者用命令树 XML 表达，否则每个实验都会在模块里留一份要长期维护的实现。
 *
 * <h2>边界：为什么脚本这么薄</h2>
 * <p>
 * 每个脚本都只是「用 {@code fleet.cmd} 拼一棵命令树 + 调 {@code fleet.sworn} 的协议常量」。
 * 这么薄的收益是可替换：换业务场景时改 XML 或换脚本名，不动编排层。
 * 代价是脚本不能做复杂计算 —— 需要计算的场景请用适配器（{@code load} 那条路），
 * 那里是类型安全的 Java 代码。
 *
 * <h2>并发约定</h2>
 * <p>
 * 脚本实例可能被多个玩家共享（同一个 {@code PlayerScript} 被并发调用），
 * 所以实现必须是<b>无状态</b>的：每个玩家的可变数据只存在于命令树实例与
 * {@code CommandContext} 里，不要写成脚本对象的字段。
 */
package com.zyd.game.windowbench.fleet.script;
