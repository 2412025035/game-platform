package com.zyd.game.gameserver.zone.placement;

/**
 * <b>运行期租约的写口</b>（P1c 过渡期只开放一个动作：{@code DRAINING → FLUSHED}）。
 *
 * <p><b>为什么游戏服可以写这一列</b>：只有旧主知道「自己已经把该单元的用户排空并刷完库」。
 * 完整方案是旧主向控制面上报、由控制面写租约；当前没有独立控制面进程，所以旧主用
 * <b>带 {@code OwnerEpoch} 与 {@code State='DRAINING'} 条件的单条 UPDATE</b> 完成这一步。
 * 条件更新保证：代次已推进 / 状态已变时，这条迟到的上报不会覆盖新主。
 *
 * <p><b>写口不提供改 owner/epoch 的方法</b>：切主仍由控制面（ops / GM）做；
 * 游戏服只上报「我刷完了」，不自己决定「谁来接」。
 *
 * <p><b>并发</b>：实现会被排空线程调用；单条 SQL 由数据库串行化。
 */
public interface PlacementLeaseWriter {

    /**
     * 把 {@code DRAINING} 的租约标成 {@code FLUSHED}。
     *
     * @param unitId        合服单元
     * @param expectedEpoch 旧主上报时的代次（必须与库里一致）
     * @return {@code true} = 更新了一行；{@code false} = 代次/状态已变（有人先切了，或已上报过）
     */
    boolean markFlushed(int unitId, long expectedEpoch);
}
