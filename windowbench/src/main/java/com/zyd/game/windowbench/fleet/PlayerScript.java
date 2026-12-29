package com.zyd.game.windowbench.fleet;

/**
 * 一条玩家行为脚本：进游戏之后这个玩家会干什么。
 * <p>
 * 脚本用<b>Java 写</b>（不是配置里描述行），理由是业务请求的参数常常要从上一条的响应里推出来
 * （例如"先查到小队 Id，再按 Id 查详情"），用配置描述反而会变成一门自制的小语言，
 * 既不能调试也不能补全。编排<b>顺序</b>用 XML（人类可读、可复用），
 * 单个玩家的<b>行为</b>用 Java（能表达条件、循环与依赖）。
 *
 * <h2>写脚本的约定</h2>
 * <ul>
 *   <li>每条业务消息都走 {@link VirtualPlayer#exchange} / {@link VirtualPlayer#exchangeExpect}，
 *       否则那一条不会进入成功率与延迟统计；</li>
 *   <li>不要捕获异常"让它过去"：失败必须抛出去，由 {@link PlayerFleet} 统一分类计数。
 *       脚本里吞掉异常会让承载量看起来虚高；</li>
 *   <li>不要 sleep 来"模拟思考时间"：那只会降低压测强度，掩盖服务端的能力上限。
 *       需要间隔时用 {@link PlayerFleet} 的节流参数统一控制。</li>
 * </ul>
 */
public interface PlayerScript {

    /**
     * 脚本名，用于在场景 XML 与命令行里引用。
     */
    String name();

    /**
     * 这个脚本代表什么业务行为（写进报告，便于后人看懂这轮压的是什么）。
     */
    String description();

    /**
     * 登录成功之后、进入 {@link #run} 循环之前，只执行一次的"上手动作"。
     * <p>
     * 为什么需要这个钩子：有些业务的接口带<b>状态前提</b> —— 例如必须先完成一次
     * 初始化或加入操作，后续请求才谈得上压测。这件事通常只能做一次，
     * 所以不能写入每轮都跑的 {@link #run}。
     * <p>
     * 约定：这里发的请求同样计入业务指标（它就是玩家的第一条业务操作，与登录那种
     * "独立阶段"不同），失败直接抛出 —— 抛出去会让整个玩家按失败处理，
     * 并被判成前提类退化，而不是污染容量结论。
     */
    default void onLoggedIn(VirtualPlayer player) throws Exception {
        // 默认什么都不做：绝大多数脚本登录后直接进循环。
    }

    /**
     * 一轮压测<b>开始之前</b>只调用一次，告诉脚本这一轮一共多少个玩家。
     * <p>
     * 为什么需要这个钩子：多玩家交互的编排要知道总人数才能说清"分了几组、有没有不完整的组"，
     * 而这是运行参数（{@code --players}），脚本自己看不到。放在这里而不是让脚本去猜：
     * 猜出来的组数一旦与真实不符，报告里的"发布/取走"就对不上玩家数，
     * 而那种不一致会被误读成"有玩家掉队"。
     * <p>
     * 实现约定：必须是<b>幂等且可重入</b>的 —— {@code --sweep} 会用同一份脚本跑多个档位，
     * 每档都会调用一次。所以实现里要"重置上一档的计数"，而不是累加。
     *
     * @param totalPlayers 本轮配置的玩家数
     */
    default void onRunStarted(int totalPlayers) throws Exception {
        // 默认什么都不做：绝大多数脚本与总人数无关。
    }

    /**
     * 执行一轮。由虚拟玩家在自己的线程里调用。
     *
     * @param player 该玩家自己的会话对象
     * @throws Exception 任何失败都直接抛出，由舰队统一分类
     */
    void run(VirtualPlayer player) throws Exception;
}
