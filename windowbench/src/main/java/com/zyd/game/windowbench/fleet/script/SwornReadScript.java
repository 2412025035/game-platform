package com.zyd.game.windowbench.fleet.script;

import com.zyd.game.windowbench.fleet.PlayerScript;
import com.zyd.game.windowbench.fleet.VirtualPlayer;
import com.zyd.game.windowbench.fleet.sworn.SwornReadPath;
import com.zyd.game.windowbench.fleet.sworn.SwornTeamOps;

/**
 * <b>{@code sworn-read}</b>：结义模块的读型稳态 —— 先建队（每玩家一次），
 * 再拉自己的结义信息 → 拉分片小队榜 → 拉可邀请成员。
 *
 * <h2>它回答的问题</h2>
 * "玩家持续在结义界面操作，整服能扛多少" —— 这个序列对应玩家打开结义界面时真实发生的事，
 * 是"整体业务场景"压测的代表：三次请求里有一次返回列表（{@code 80_4}），
 * 所以它同时压到"轻读"和"重读"两条路径，这正是单模块窗口测试看不到的东西。
 *
 * <h2>为什么要先建队</h2>
 * 读接口带<b>状态前提</b> —— 不在小队里时 {@code 80_0} 直接回
 * {@code 176005 USER_NOT_IN_TEAM}（{@code SwornHandler.getSwornInfo}），脚本只能空转就退出。
 * 实测过这一版：10 个玩家各发 1 条请求就全部退出，报告只能判成"前提类退化"。
 * <p>
 * 建队是<b>写操作</b>，所以这个脚本不是纯读脚本。它每玩家只建一次队，
 * 相对稳态的成百上千条读可以忽略，但它确实压到了写路径与 RMI 异步流程。
 *
 * <h2>与 {@link SwornReadyScript} 的区别（读报告时必须知道）</h2>
 * <ul>
 *   <li>本脚本假设账号<b>本来就</b>满足结义门槛（生产语义下的真实玩家）——
 *       跑不通就说明"这个服上结义确实没开放/没到条件"，属于服务端配置问题；</li>
 *   <li>{@code sworn-ready} 会先开后门把账号养成，代价是"这批玩家的数据形态"
 *       与真实高等级玩家不同，所以它的数字只能当<b>下限参考</b>。</li>
 * </ul>
 * 两者的读路径是同一个方法（{@link SwornReadPath#runReadPath}），不复制 ——
 * 复制一份必然漂移，而漂移之后"两版对比"这个用途就失效了。
 *
 * <h2>并发约定</h2>
 * 无状态，可以被全部玩家线程共享。
 */
final class SwornReadScript implements PlayerScript {

    @Override
    public String name() {
        return "sworn-read";
    }

    @Override
    public String description() {
        return "结义界面读型稳态：建队(80_2，每玩家一次) → 结义信息(80_0) → 分片小队榜(80_4) → 可邀请成员(80_16)";
    }

    @Override
    public void onLoggedIn(VirtualPlayer player) throws Exception {
        SwornTeamOps.createTeam(player);
        SwornTeamOps.awaitTeamUsable(player);
    }

    @Override
    public void run(VirtualPlayer player) throws Exception {
        SwornReadPath.runReadPath(player);
    }

    @Override
    public void burst(VirtualPlayer player, int times) throws Exception {
        SwornReadPath.burstLightReads(player, times);
    }

    @Override
    public String burstDescription() {
        return SwornReadPath.BURST_DESCRIPTION;
    }
}
