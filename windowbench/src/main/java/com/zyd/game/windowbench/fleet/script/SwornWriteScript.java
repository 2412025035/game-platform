package com.zyd.game.windowbench.fleet.script;

import com.zyd.game.windowbench.fleet.PlayerScript;
import com.zyd.game.windowbench.fleet.VirtualPlayer;
import com.zyd.game.windowbench.fleet.sworn.Backdoor;
import com.zyd.game.windowbench.fleet.sworn.SwornShopOps;
import com.zyd.game.windowbench.fleet.sworn.SwornTeamOps;

/**
 * <b>{@code sworn-write}</b>：结义写型稳态 —— 把消息真正送进
 * {@code sworn_user} / {@code sworn_team} / {@code sworn_global} 三个模块。
 *
 * <h2>为什么必须与 {@link SwornReadyScript} 分开</h2>
 * {@code sworn-ready} 的稳态是 {@code 80_0} / {@code 80_4} / {@code 80_16} 三条<b>读</b>命令，
 * 它们走的是 {@code SwornHandler.getSwornInfo} / {@code SwornTeamInfos} 这类读模型，
 * <b>一条消息都不会进 Actor</b>（实测：2026-09-28 23:29 的 10 玩家一轮里，
 * 服务端日志中 {@code sworn} 只匹配到上报器自己的行，没有任何模块活动）。
 * 所以"读型稳态"与"写型稳态"是两个不同的负载，混在一个脚本里就再也说不清
 * "这一轮到底压到了谁"。
 *
 * <h2>三个模块各自被哪一步打到</h2>
 * <table border="1">
 *   <caption>触发链</caption>
 *   <tr><th>模块</th><th>触发点</th><th>本脚本里的步骤</th><th>频率</th></tr>
 *   <tr><td>{@code sworn_global}</td>
 *       <td>跨服 {@code SwornGlobalActorGateway.dispatchUser} / {@code dispatchTeam}</td>
 *       <td>建队、退队</td><td>稳态循环</td></tr>
 *   <tr><td>{@code sworn_team}</td>
 *       <td>{@code SwornTeamActorModule.planQuit(...)}</td>
 *       <td>退队</td><td>稳态循环</td></tr>
 *   <tr><td>{@code sworn_user}</td>
 *       <td>{@code SwornEventHandler.finishTask} → {@code SwornUserActorModule.addScore}</td>
 *       <td>购买 → 完成结义任务</td><td><b>每人一次</b></td></tr>
 * </table>
 *
 * <h2>{@code sworn_user} 为什么只能是"每人一次"</h2>
 * 任务项 {@code normal_task.xml} 的 {@code <TaskItem id="3" ... finishTimesLimit="1"/>}，
 * 每天只能完成 1 次。这不是脚本的缺陷，而是这条业务路径的<b>固有到达率</b> ——
 * 做容量规划时"每人每天一次"这个量级本身就是结论的一部分
 * （所以 {@code sworn_user} 的额度需求天然远低于热点模块）。
 * 想让它出现更大的瞬时并发，做法是<b>加大 {@code --players}</b>，而不是拉长时长。
 *
 * <h2>读报告时必须知道的两条</h2>
 * <ul>
 *   <li>前置条件与 {@code sworn-ready} 相同：都走 {@link Backdoor#prepareSworn}
 *       （后门养成，不改共享玩法配置）；</li>
 *   <li>本脚本的稳态是<b>建队/退队循环</b>，因此它压出来的吞吐远低于读型稳态 ——
 *       两者<b>不可直接比较</b>，要比较的是同一脚本不同玩家数之间的曲线。</li>
 * </ul>
 * <p>
 * 另外：{@code sworn-write} 每轮消耗账号的"当天没用过"状态（商店购买挂在
 * {@code finishTimesLimit="1"} 的任务项上），所以<b>账号池复用</b>时第二个档位起会撞
 * {@code 8004 REACH_BUY_TIMES_LIMIT} —— 跑之前先确认池里"当天没用过"的号够不够。
 *
 * <h2>并发约定</h2>
 * 无状态，可以被全部玩家线程共享。
 */
final class SwornWriteScript implements PlayerScript {

    @Override
    public String name() {
        return "sworn-write";
    }

    @Override
    public String description() {
        return "结义写型稳态（后门养成 → 建队 → 商店购买 → 完成结义任务 → 退队，稳态循环建队/退队）";
    }

    @Override
    public void onLoggedIn(VirtualPlayer player) throws Exception {
        Backdoor.prepareSworn(player);
        SwornTeamOps.createTeam(player);
        SwornTeamOps.awaitTeamUsable(player);
        // 完成结义任务要求"已在小队里"（SwornEventHandler 会先看 swornTeamId），
        // 所以这两步必须排在 awaitTeamUsable 之后。
        SwornShopOps.buyFromShop(player);
        SwornShopOps.finishSwornShopBuyTask(player);
        SwornTeamOps.quitTeam(player);
        SwornTeamOps.awaitTeamGone(player);
    }

    @Override
    public void run(VirtualPlayer player) throws Exception {
        // 稳态只做"建队 → 退队"：退队没有次数限制与消耗，是唯一能持续循环的写路径。
        SwornTeamOps.createTeam(player);
        SwornTeamOps.awaitTeamUsable(player);
        SwornTeamOps.quitTeam(player);
        SwornTeamOps.awaitTeamGone(player);
    }
}
