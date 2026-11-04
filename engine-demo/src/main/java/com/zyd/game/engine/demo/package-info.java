/**
 * 示例模块的<b>入口与示例实现</b>：可运行的服务器入口，以及给引擎当示例用的 handler / extension。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.demo.RunEngine}（单独起一个引擎进程的 main，
 * 供"压测端与被测端分进程 / 分机器"用）、子包 {@code demo.extension} 与 {@code demo.handler}
 * （示例扩展与示例处理器，由引擎按配置里的类名反射创建）。
 *
 * <p>
 * <b>依赖方向</b>：本包只依赖 {@code com.zyd.game.engine}（以及 JDK）——
 * 它是我刻意放成"消费方示例"的位置，所以不允许引擎反向依赖它；
 * 一旦引擎 import 了本包，这条单向边就断了，示例也就不能再演示"外部怎么接引擎"。
 * {@code demo.handler} / {@code demo.extension} 里含 package-private 类型，
 * 引擎要反射实例化它们，所以由本模块在 {@code module-info} 里 {@code opens} 给引擎（见那里的说明）。
 *
 * <p>
 * <b>边界</b>：这里放的是"能跑起来的示例"，不是产品配置。真实部署的配置目录、proto 资源路径
 * 由启动脚本按机器注入（引擎只认系统属性，见 {@code SystemPropertyKeys}）——
 * 我把这条写在这里，是因为示例里的路径全是占位值，照抄进生产会得到"文件找不到"的启动失败。
 */
package com.zyd.game.engine.demo;
