package com.zyd.game.windowbench.fleet.script;

import com.zyd.game.windowbench.fleet.PlayerScript;
import com.zyd.game.windowbench.fleet.VirtualPlayer;

/**
 * <b>{@code idle}</b>：挂着不发任何业务消息，量"在线玩家"本身的成本。
 *
 * <h2>它回答的问题</h2>
 * "服务器能维持多少在线连接" —— 这与"能处理多少请求"是<b>两个不同的上限</b>，
 * 做容量规划时两个都要量。只压请求量测不出长连接本身的开销
 * （心跳、在线状态、内存驻留），反过来只挂连接也测不出 handler 与下游的能力。
 *
 * <h2>为什么它是最干净的连接承载量测试</h2>
 * 除了登录之外一条消息都不发，所以测出来的上限完全由"连接与在线状态"决定，
 * 不会被业务路径的耗时掩盖。实测里 {@code --players} 能放到几千档，
 * 而带业务的脚本几百档就开始受下游拖累 —— 那个差距就是"连接本身很便宜"的证据。
 *
 * <h2>并发约定</h2>
 * 无状态（{@link #run} 什么都不做），可以被全部玩家线程共享。
 */
final class IdleScript implements PlayerScript {

    @Override
    public String name() {
        return "idle";
    }

    @Override
    public String description() {
        return "只登录不操作：量长连接与在线状态的维持成本";
    }

    @Override
    public void run(VirtualPlayer player) {
        // 什么都不做。存在的意义就是"占着一个在线连接"。
    }
}
