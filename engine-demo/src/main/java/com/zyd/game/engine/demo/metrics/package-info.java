/**
 * <b>引擎指标接口的可运行样例</b>：把 {@code EngineMetrics} 的约定落成一段能直接跑的代码。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.demo.metrics.RateLoggingMetrics} ——
 * 回调里只做 {@code AtomicLong} 累加（零分配、不拼串、不抛异常），
 * 秒级速率与压缩比交给一个独立 daemon 线程打印。
 *
 * <p>
 * <b>依赖方向</b>：本包只依赖 {@code com.zyd.game.engine.api.metrics}（接口）、
 * SLF4J（日志）与 JDK。它<b>不</b>依赖引擎实现（{@code com.zyd.game.engine}）——
 * 指标接口的消费者本来就可能是外部进程或监控采集端，让它依赖引擎实现就等于
 * 把"接入方只需要一个接口"这件事说反了。
 *
 * <p>
 * <b>边界</b>：这是样例，不是监控产品。它不做分位数直方图、不按 msgType 拆标签、
 * 不导出到外部系统；它<b>不自行注册</b>，注册由启动方决定（见
 * {@code RunEngine} 的 {@code --metrics} 开关）。真实部署里请把它换成你自己的实现，
 * 但<b>回调里那三条硬约束（不阻塞、不抛异常、不拼字符串）必须照抄</b>。
 */
package com.zyd.game.engine.demo.metrics;