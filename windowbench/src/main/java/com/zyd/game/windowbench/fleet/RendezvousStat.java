package com.zyd.game.windowbench.fleet;

/**
 * 一个<b>跨玩家会合点</b>的状态快照（供报告渲染与判定）。
 *
 * <h2>为什么必须有这个快照</h2>
 * 多玩家交互（A 建队 → B 加入）引入了一类全新的失败：<b>B 等不到 A</b>。
 * 它在报告上的长相与"服务端撑不住"几乎一样 —— 玩家中途退出、峰值在线不足、吞吐偏低。
 * 不把"发布/取走/等超时"这三个数打出来，读报告的人只能猜；
 * 而这一类的处理方向（修编排前提）与容量问题<b>完全相反</b>。
 *
 * <h2>三个数怎么读</h2>
 * <ul>
 *   <li>{@code published} —— 发布方（例如队长）成功放进去的次数；</li>
 *   <li>{@code taken} —— 取用方（例如队员）成功取走的次数；</li>
 *   <li>{@code waitedOut} —— <b>有界等待用尽</b>的次数。这是唯一"确定有问题"的信号：
 *       它意味着某个取用方一直没等到它那一组的发布方（对方登录失败 / 建队失败 /
 *       被业务拒绝带走了），此时那一轮的负载<b>没有按配置成立</b>。</li>
 * </ul>
 * {@code published == taken} 且 {@code waitedOut == 0} 才是"每一组都配对成功"。
 * 注意 {@code published > taken} 不一定是错：发布方可能先跑完而取用方还在等 ——
 * 所以判定只看 {@code waitedOut}（精确信号），与额度判定只看 {@code denied} 同一口径。
 *
 * @param channel    通道名（例如 {@code teamId}）
 * @param published  发布次数
 * @param taken      取走次数
 * @param waitedOut  等超时次数
 */
public record RendezvousStat(String channel, long published, long taken, long waitedOut) {

    /** 这一路会合是否正常：没有人等到超时。 */
    public boolean healthy() {
        return waitedOut == 0;
    }
}
