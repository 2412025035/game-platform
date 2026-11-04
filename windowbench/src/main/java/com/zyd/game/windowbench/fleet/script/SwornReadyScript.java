package com.zyd.game.windowbench.fleet.script;

import com.zyd.game.windowbench.fleet.PlayerScript;
import com.zyd.game.windowbench.fleet.VirtualPlayer;
import com.zyd.game.windowbench.fleet.sworn.Backdoor;
import com.zyd.game.windowbench.fleet.sworn.SwornReadPath;
import com.zyd.game.windowbench.fleet.sworn.SwornTeamOps;

/**
 * <b>{@code sworn-ready}</b>：<b>带后门准备的</b>结义读型稳态 —— 与 {@link SwornReadScript}
 * 完全相同的读路径，但登录后先把这个账号"养成"到满足结义门槛（主公等级 ≥ 12、主线通过 1#3）。
 *
 * <h2>为什么要有这一版（而不是直接改 {@code sworn-read}）</h2>
 * 两者代表<b>两种前提</b>，报告里必须能区分：
 * <ul>
 *   <li>{@link SwornReadScript}：账号<b>本来就</b>满足门槛（生产语义下的真实玩家）。
 *       跑不通就说明"这个服上结义确实没开放/没到条件"，属于服务端配置问题；</li>
 *   <li>本脚本：账号是<b>压测端养成</b>的。它绕开了共享玩法配置的放宽，
 *       代价是"这批玩家的数据形态"与真实高等级玩家不同，所以它的数字只能当<b>下限参考</b>。</li>
 * </ul>
 * 把两者混成一个脚本，就再也说不清"这一轮为什么能跑通"了。
 *
 * <h2>它的已知缺陷：并发一高就会有玩家撞 {@code 176012}</h2>
 * 后门（{@code 999_0} 加主公经验、{@code 999_4} 跳主线）的<b>响应回来了</b>，
 * 不代表服务端的<b>业务开放判定</b>已经能看到它。实测 30 个玩家并发时每次都有 2~4 个
 * 在建队上收到 {@code 176012 BUSINESS_NOT_OPEN}，60 个玩家时更差（中途退出 13~21 人）。
 * <p>
 * 压测端只能"有界地等"（{@link SwornTeamOps#createTeam} 里 15 × 200ms），
 * 而等就是在浪费窗口 —— 所以<b>要做容量测量请改用
 * {@link SwornReadScript} + 事先 {@code --qualify} 养成</b>，
 * 把这个竞态挪到压测之前。本脚本保留下来是因为它"不需要事先准备"，
 * 适合快速验证链路是否通。
 *
 * <h2>并发约定</h2>
 * 无状态，可以被全部玩家线程共享。
 */
final class SwornReadyScript implements PlayerScript {

    @Override
    public String name() {
        return "sworn-ready";
    }

    @Override
    public String description() {
        return "结义读型稳态（先开后门养成账号：主公等级拉满 + 主线到 1#3）→ 建队 → 读路径";
    }

    @Override
    public void onLoggedIn(VirtualPlayer player) throws Exception {
        Backdoor.prepareSworn(player);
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
