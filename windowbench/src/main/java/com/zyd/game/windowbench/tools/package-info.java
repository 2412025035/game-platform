/**
 * IDE 入口：把参数写成常量，在 IDE 里点 Run 就能跑，不必拼一长串命令行。
 *
 * <h2>定位</h2>
 * <p>
 * 每个类对应 {@code cli} 里的一个入口（{@code RunSingle} / {@code RunScenario} / {@code RunFleet} /
 * {@code RunFleetAgainstStub} / {@code GenerateAdapterSkeleton}），另加进程内启动自有引擎的
 * {@code RunOwnEngineBaseline} 与两个测试工具（{@code UdpLossProxy} 丢包代理、
 * {@code GenerateAdapterSkeleton} 骨架生成）。
 *
 * <h2>边界：这里只许有参数装配</h2>
 * <p>
 * 业务逻辑一律留在 {@code cli} / {@code fleet} / {@code scenario} —— 一旦逻辑长进 IDE 入口，
 * 命令行与 IDE 两条路就会分叉，而分叉的表现是「IDE 里能复现、命令行不能」（或者反过来），
 * 排查时最容易被引到「是不是构建产物旧了」上。
 * <p>
 * 进程内起引擎的那几个入口要注意：<b>引擎的日志绑定</b>（{@code slf4j-simple}）只在 test 作用域，
 * 发行包里没有它，所以在发行包里跑进程内基准会以「初始化日志失败」起不来 —— 那是设计如此，
 * 不是缺依赖。
 *
 * <h2>并发约定</h2>
 * <p>
 * 全部是 {@code main} 入口，进程内只跑一次；参数是常量，所以<b>同一个类不允许多线程同时调用</b>
 * （改常量再并发调用会互相干扰）。需要并发跑多组参数时，各起一个 JVM。
 */
package com.zyd.game.windowbench.tools;
