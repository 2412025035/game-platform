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
     * 为什么需要这个钩子：有些业务的读接口带<b>状态前提</b> —— 例如结义的读接口在玩家
     * 还没加入小队时一律回 {@code 176005}，所以必须先建队（{@code 80_2}）才谈得上压读路径。
     * 这件事只能做一次（第二次会回"已在队伍中"），所以不能写入每轮都跑的 {@link #run}。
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
     * 每轮末尾连续补发 {@code times} 条<b>轻请求</b>（提高请求密度）。
     * <p>
     * 由 {@code PlayerFleet} 在 {@link #run} 之后、收工判定之前调用（<b>含最后一轮</b>），
     * 只在配置里 {@code burstPerRound > 0} 时发生。
     * <p>
     * <b>默认实现直接抛</b>，而不是静默什么都不做：能走到这里说明配置校验
     * （{@code FleetConfig.SUPPORTS_BURST}）漏了。静默的后果是"配置里写了补 10 条、
     * 报告里请求数却对不上"，而报告上看不出差别；抛出来至少能定位。
     * <p>
     * 实现约定：这里发的请求<b>照常计入业务指标</b>（它就是负载的一部分），
     * 并且要能连续发 —— 补发的意义是"在一条重请求之后跟一串轻请求"，
     * 而不是"多跑一轮"（重复整轮不会改变密度，见 {@code SwornReadPath#burstLightReads}）。
     *
     * @param times 连续发几条；≤0 时什么都不做
     */
    default void burst(VirtualPlayer player, int times) throws Exception {
        throw new UnsupportedOperationException(name() + " 不支持 --burst 轻请求突发");
    }

    /**
     * 补发的轻请求是什么（写进报告的那一行）。空串 = 该脚本不支持突发。
     * <p>
     * 存在的理由：报告里要写清"这一轮多出来的请求是什么、压到了谁"。
     * 引擎不认识具体业务，所以这句话只能由脚本提供 —— 否则
     * {@code FleetRun} / {@code FleetMain} 就得各自硬编码一个结义命令号，
     * 那正是这次分包要消掉的耦合。
     * <p>
     * 与 {@link #burst} 必须一致：非空 = 支持突发。这条一致性由
     * {@code FleetConfigTest#burstWhitelistMatchesScriptsThatDeclareBurst} 守住。
     */
    default String burstDescription() {
        return "";
    }

    /**
     * 执行一轮。由虚拟玩家在自己的线程里调用。
     *
     * @param player 该玩家自己的会话对象
     * @throws Exception 任何失败都直接抛出，由舰队统一分类
     */
    void run(VirtualPlayer player) throws Exception;
}
