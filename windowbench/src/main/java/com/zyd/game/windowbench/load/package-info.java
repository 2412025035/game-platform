/**
 * 负载 SPI 与两种实现：内置模拟负载、真实业务适配器（{@code --adapterClass} / {@code --adapterSource}）。
 *
 * <h2>定位</h2>
 * <p>
 * {@link com.zyd.game.windowbench.load.LoadSource} 是「一个窗口里灌什么」的唯一抽象；
 * {@link com.zyd.game.windowbench.load.SyntheticLoad} 是内置的 IO + CPU 混合负载（无参构造，
 * 参数由 {@code prepare(plan)} 注入，所以能被 {@code --adapterClass} 直接点名）；
 * {@link com.zyd.game.windowbench.load.AdapterLoader} 负责把使用者写的适配器
 * <b>就地编译并加载</b>（{@code ToolProvider.getSystemJavaCompiler()}）。
 *
 * <h2>为什么是「使用者写适配器」而不是反射调业务方法</h2>
 * <ul>
 *   <li>反射只能应付「一个静态方法 + 固定参数表」，而真实压测常是「先读快照判断、再写、再回读校验」；</li>
 *   <li>适配器是类型安全的：参数与返回类型编译期就检查，业务改签名时立刻报错；</li>
 *   <li>适配器活在<b>业务侧</b>，本模块不必认识任何业务类，也就不会与业务耦合。</li>
 * </ul>
 *
 * <h2>边界：适配器跑在 fork 出的子进程里</h2>
 * <p>
 * {@code BenchExecutor} 每个窗口 fork 一个 JVM，所以：
 * <ul>
 *   <li>适配器<b>不能</b>依赖父进程的内存状态（例如父进程加载过的类与静态变量）；</li>
 *   <li>父进程的 {@code -D} 不会自动继承 —— 只有 {@code windowbench.} 与 {@code com.zyd.game.actor.}
 *       两个前缀会被显式转发（子进程是独立 JVM）。新增「给被测进程用的开关」时，
 *       属性名必须落在被转发的那个前缀里，否则现象是「命令行传了、被测进程里没反应」。</li>
 * </ul>
 *
 * <h2>并发约定</h2>
 * <p>
 * 适配器实例在子进程里被单个驱动入口串行调用（一个 actor 一个窗口），
 * 不要假设它会被并发调用；需要并发的负载请提交到 actor 里，而不是在适配器里自己开线程。
 */
package com.zyd.game.windowbench.load;
