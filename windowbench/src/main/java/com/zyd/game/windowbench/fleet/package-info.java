/**
 * 舰队压测：按档位造玩家、登录、跑脚本、采点，并把逐档位结果汇成承载量结论。
 *
 * <h2>定位</h2>
 * <p>
 * 本包是「端到端、连真实游戏服」那条路的业务层：{@link com.zyd.game.windowbench.fleet.FleetConfig}
 * 读 XML 并在开跑前做校验，{@link com.zyd.game.windowbench.fleet.PlayerFleet} 负责编排，
 * {@link com.zyd.game.windowbench.fleet.VirtualPlayer} 是一个玩家（连接、登录、业务请求、采点），
 * {@link com.zyd.game.windowbench.fleet.FleetMetrics} 汇总计数，
 * {@link com.zyd.game.windowbench.fleet.CapacityReport} 把逐档位结果变成「实测边界 / 退化起点 / 建议承载量」。
 * <p>
 * 另有一组「读服务端工作区」的类（{@code ServerWorkspace}、{@code ZoneResolver}、
 * {@code WorkspacePasswordCipher}）：{@code --zone=auto} 靠它们从服务端配置里解析出地址与端口，
 * 免得每次手工抄 host / port / zoneId。
 *
 * <h2>并发约定</h2>
 * <p>
 * 默认<b>一个玩家一个虚拟线程</b>（{@code Executors.newVirtualThreadPerTaskExecutor()}）；
 * 把 {@code threads} 配成非 0 才退回固定平台线程池 —— 这是给「平台线程被打满时想看真实上限」
 * 的场景留的，不是默认路径。玩家列表用 {@code Collections.synchronizedList}，
 * 采集路径上<b>没有锁</b>：计数走 {@link java.util.concurrent.atomic.LongAdder}。
 * <p>
 * 因此：共享状态只允许通过 {@code FleetMetrics} 这类无锁计数器传递；玩家之间不要互相等待，
 * 否则虚拟线程的调度优势立刻消失，数字也变成「谁在等谁」而不是承载量。
 *
 * <h2>边界</h2>
 * <p>
 * 本包依赖 {@code client}（真实连接）与通用层，<b>不依赖</b> {@code cli}；
 * 内置脚本与命令树分别在 {@code fleet.script} / {@code fleet.cmd}；具体业务协议由使用方
 * 实现 {@code PlayerScript} 或配合通用编排原语接入。
 * 配置一律 XML（不写 properties），理由见模块文档：键有层级、需要注释、要能整体 diff。
 */
package com.zyd.game.windowbench.fleet;
