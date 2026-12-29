/**
 * 内置玩家脚本与注册入口 {@link com.zyd.game.windowbench.fleet.script.BuiltinScripts}。
 *
 * <h2>定位</h2>
 * <p>
 * 目前内置脚本只有 {@code idle}（只登录不操作，量长连接与在线状态维持成本）。
 * 具体业务脚本由使用方实现 {@code fleet.PlayerScript} 并通过 {@code fleet.Scripts#register}
 * 注册，或在 XML 编排中用通用原语描述。
 * <p>
 * 脚本是 {@code fleet.PlayerScript} 的实现，按名字被配置引用。本包只放「开箱就能跑」
 * 且不绑定具体业务协议的脚本；一次性实验脚本不该进来 —— 它们该写成用例，
 * 或者用命令树 XML 表达，否则每个实验都会在模块里留一份要长期维护的实现。
 *
 * <h2>边界</h2>
 * <p>
 * 脚本只依赖通用命令层与玩家会话接口，不引用任何具体业务协议常量。
 * 需要计算或强类型逻辑的业务场景请用适配器（{@code load} 那条路）。
 *
 * <h2>并发约定</h2>
 * <p>
 * 脚本实例可能被多个玩家共享（同一个 {@code PlayerScript} 被并发调用），
 * 所以实现必须是<b>无状态</b>的：每个玩家的可变数据只存在于命令树实例与
 * {@code CommandContext} 里，不要写成脚本对象的字段。
 */
package com.zyd.game.windowbench.fleet.script;
