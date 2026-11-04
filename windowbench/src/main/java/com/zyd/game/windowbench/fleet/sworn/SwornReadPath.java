package com.zyd.game.windowbench.fleet.sworn;

import com.zyd.game.windowbench.fleet.VirtualPlayer;

/**
 * <b>结义读路径</b>：{@code SwornReadScript} 与 {@code SwornReadyScript} 共用的三条请求，
 * 外加"连续补发轻读"这个提密度的动作。
 *
 * <h2>为什么单独一个类</h2>
 * 两版脚本的<b>唯一</b>区别是"账号怎么来的"（本来就满足门槛 / 压测端用后门养成），
 * 读路径必须逐字节一致 —— 否则两轮数字的差异里会混进"路径也改了"这个变量，
 * 而那个差异恰恰是这两版存在的意义（对比"真实玩家"与"养成玩家"）。
 *
 * <h2>为什么 {@code 80_16} 用 {@code exchangeExpectIfPresent} 而不是 {@code exchangeExpect}</h2>
 * 服务端 {@code SwornHandler.getRecommendSwornUsers} 的<b>成功路径不写 {@code resultConst}</b>
 * （只写 {@code recommendList}），失败路径才写。同文件其它处理器（{@code getSwornInfo} 等）
 * 成功路径都会写 {@code ResultConst.SUCCESS}，所以这是那一处的不一致。
 * <p>
 * 用"必须等于 1"去校验它的后果实测过：所有 10 个玩家的 {@code 80_16} 都被判成
 * {@code resultConst=0} 业务失败，业务成功率被压到 66.7%，看起来像服务端坏了。
 * 而真实客户端读的是 {@code recommendList}，根本不会因为这个字段缺失而失败 ——
 * 压测端要复刻客户端的判定，否则量到的是"脚本的口径"而不是"服务端的负载"。
 * <p>
 * 判定写成"<b>字段在场且不等于成功值才算失败</b>"：这样既接受成功路径的字段缺失，
 * 又能抓住失败路径真的写进去的错误码（例如 {@code 176005}）——
 * 直接换成不校验的 {@code exchange} 会把真失败静默吞掉，那是这个工程明确禁止的。
 *
 * <h2>并发约定</h2>
 * 无状态静态方法；每个玩家的调用都在它自己的线程上串行发生。
 */
public final class SwornReadPath {

    /**
     * 轻读突发的说明（报告里那一行）。
     * <p>
     * 只有这一份定义：{@code SwornReadScript} / {@code SwornReadyScript} 的
     * {@code burstDescription()} 与报告渲染都取它。写成两份的话，
     * "报告里写的"和"实际发的"会各漂各的 —— 而报告的全部价值就在于它是真的。
     */
    public static final String BURST_DESCRIPTION =
            SwornProtocol.CMD_INFO + "（结义信息轻读，只压 handler 与读模型，不进 Actor 模块）";

    private SwornReadPath() {
    }

    /**
     * 发一轮读路径：结义信息 → 分片小队榜 → 可邀请成员。
     *
     * @param player 已在小队里的玩家（不在队里时第一条就会回 {@code 176005}）
     */
    public static void runReadPath(VirtualPlayer player) throws Exception {
        player.exchangeExpect(SwornProtocol.CMD_INFO, null,
                SwornProtocol.FIELD_RESULT, SwornProtocol.RESULT_OK);

        player.exchangeExpect(SwornProtocol.CMD_TEAM_SHARDING, request -> {
            request.putInt("start", 0);
            request.putInt("end", 20);
        }, SwornProtocol.FIELD_RESULT, SwornProtocol.RESULT_OK);

        player.exchangeExpectIfPresent(SwornProtocol.CMD_RECOMMEND, request -> {
            request.putInt("requireNum", 10);
            request.putBool("isBuddy", false);
        }, SwornProtocol.FIELD_RESULT, SwornProtocol.RESULT_OK);
    }

    /**
     * 连续发 {@code times} 条轻读（{@link SwornProtocol#CMD_INFO}），用来提高请求密度。
     * <p>
     * <b>为什么"重复整轮"提不了密度</b>：真实客户端是<b>串行</b>的（一条请求结束才发下一条），
     * 所以请求密度就等于 {@code 1 / Σ(每轮各条请求的延迟)}。把同一轮重复两遍只是把
     * Σ 翻倍、把轮数减半，密度不变。要提密度只有两条路：加玩家数，或者
     * <b>在重请求之后跟一串轻请求</b> —— 后者正是真实客户端在做的事（打开界面、
     * 状态同步、自动刷新都会连续发多条）。
     * <p>
     * 实测依据（2026-09-22，60 玩家档）：{@code 80_4}（重读）p95 约 500ms，
     * 而 {@code 80_0} p50 只有 1.7ms —— 一串 10 条只多花约 17ms，
     * 却把每轮的请求数从 3 提到 13。
     * <p>
     * <b>口径提醒</b>：{@code 80_0} / {@code 80_4} / {@code 80_16} 走的是<b>读模型</b>，
     * 一条消息都不会进 Actor 模块（见 {@code SwornReadyScript} 的注释）。
     * 所以它提的是"请求密度与 handler 压力"，<b>不是</b> Actor 侧的压力 ——
     * 报告里会把这一条写出来，避免把"请求数上去了"误读成"模块被压得更狠了"。
     * <p>
     * 由 {@code PlayerFleet} 在每轮末尾调用（<b>含最后一轮</b>），见
     * {@code FleetConfig#burstPerRound} 的白名单校验。
     *
     * @param times 连续发几条；≤0 时什么都不做
     */
    public static void burstLightReads(VirtualPlayer player, int times) throws Exception {
        for (int i = 0; i < times; i++) {
            player.exchangeExpect(SwornProtocol.CMD_INFO, null,
                    SwornProtocol.FIELD_RESULT, SwornProtocol.RESULT_OK);
        }
    }
}
