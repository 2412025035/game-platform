/**
 * <b>裸引擎入口与自检工具箱</b>：可单独启动一个引擎进程的入口，以及引擎指标样例、
 * 用户在线回收接线示例和联调工具。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.demo.RunEngine}（零外部依赖起一个引擎进程的 main，
 * 供"压测端与被测端分进程 / 分机器"用）、{@link com.zyd.game.engine.demo.CheckPlatform}
 * （部署自检）、子包 {@code demo.metrics}（{@code EngineMetrics} 样例实现）与
 * {@code demo.actor}（业务侧接线示例）。
 *
 * <p>
 * <b>依赖方向</b>：本包只依赖 {@code com.zyd.game.engine}（以及 JDK）——
 * 它位于引擎的<b>消费方</b>一侧，所以不允许引擎反向依赖它；
 * 一旦引擎 import 了本包，这条单向边就断了。
 * 原来的示例 handler / extension 类已于 2026-12 清理，本模块不再为反射开设 {@code opens}；
 * 业务侧的真实接线见 {@code mainserver}，反射扩展点契约见 {@code engine/docs/06-backlog.md}。
 *
 * <p>
 * <b>边界</b>：这里放的是"能独立起进程、能自检"的入口，不是产品配置。真实部署的配置目录、proto
 * 资源路径由启动脚本按机器注入（引擎只认系统属性，见 {@code SystemPropertyKeys}）；
 * 本模块的开发默认值只是为了让源码树里零参数可起，照抄进生产会得到"文件找不到"的启动失败。
 */
package com.zyd.game.engine.demo;
