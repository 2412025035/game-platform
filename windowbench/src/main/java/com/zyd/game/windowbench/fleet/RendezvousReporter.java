package com.zyd.game.windowbench.fleet;

import java.util.List;

/**
 * 能报告"跨玩家会合点"状态的脚本。
 *
 * <h2>为什么这个契约定义在 {@code fleet} 包而不是 {@code fleet.cmd} 包</h2>
 * 用它的地方是报告层（{@link FleetRun}），而实现它的是编排层
 * （{@code fleet.cmd.CommandScenario}）。若报告层直接 {@code instanceof} 编排层的具体类，
 * 依赖方向就变成 {@code fleet} → {@code fleet.cmd}，而后者本来就依赖前者
 * （用 {@link Scripts} / {@link VirtualPlayer}）—— 形成包级循环。
 * 把"报告需要知道什么"定义在报告层，实现方去适配，方向就是单向的。
 *
 * <h2>为什么不做成 {@link PlayerScript} 的默认方法</h2>
 * 那会让<b>每一个</b>脚本（含 4 个内置脚本）都背上一个与它无关的概念，
 * 而"这个脚本用不用会合点"是实现细节。用一个可选接口表达"能力"，
 * 报告层按能力取数，不打扰不需要它的脚本。
 *
 * <h2>并发约定</h2>
 * 实现必须允许<b>在压测结束后、从别的线程</b>调用（报告在主线程渲染，而会合点的写入
 * 发生在各玩家线程里）。所以实现要返回<b>快照</b>，不能返回活视图。
 */
public interface RendezvousReporter {

    /**
     * 全部会合点的状态快照。
     *
     * @return 没有用到会合点时返回空表（不是 null）
     */
    List<RendezvousStat> rendezvousStats();
}
