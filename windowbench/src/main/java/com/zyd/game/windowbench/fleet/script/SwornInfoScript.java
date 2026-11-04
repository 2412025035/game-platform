package com.zyd.game.windowbench.fleet.script;

import com.zyd.game.windowbench.fleet.PlayerScript;
import com.zyd.game.windowbench.fleet.VirtualPlayer;
import com.zyd.game.windowbench.fleet.sworn.SwornProtocol;

/**
 * <b>{@code sworn-info}</b>：只反复拉结义信息，把单条轻读路径压到饱和。
 *
 * <h2>它回答的问题</h2>
 * 这条读路径的<b>下限能力</b>是多少 —— 与 {@link SwornReadScript} 对比就能看出
 * "整体变慢是被重读（{@code 80_4} 返回列表）拖累，还是本来就这样"。
 * 少了这个基线，看到 {@code sworn-read} 的 p95 就分不清是"重读贵"还是"服务端整体慢"。
 *
 * <h2>为什么它不需要先建队</h2>
 * 与 {@link SwornReadScript} 不同，它<b>不校验状态前提</b>之外的东西 ——
 * 不在小队里时 {@code 80_0} 会回 {@code 176005}，脚本会按业务失败抛出并让玩家退出。
 * 所以它只适合"账号已在队里"或"只想量 handler 层"的场合；
 * 要量真实玩家的读体验用 {@link SwornReadScript}（它会先建队）。
 *
 * <h2>并发约定</h2>
 * 无状态，可以被全部玩家线程共享。
 */
final class SwornInfoScript implements PlayerScript {

    @Override
    public String name() {
        return "sworn-info";
    }

    @Override
    public String description() {
        return "反复拉结义信息(80_0)：量单条轻读路径的上限";
    }

    @Override
    public void run(VirtualPlayer player) throws Exception {
        player.exchangeExpect(SwornProtocol.CMD_INFO, null,
                SwornProtocol.FIELD_RESULT, SwornProtocol.RESULT_OK);
    }
}
