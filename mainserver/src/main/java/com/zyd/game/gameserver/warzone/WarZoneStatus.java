package com.zyd.game.gameserver.warzone;

import java.util.Optional;

import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.sync.Readiness;

/**
 * <b>GM / 运维看的战区状态读面</b>：只读，<b>不含任何写操作</b>。
 *
 * <p><b>为什么单独一个接口</b>：管理命令（{@code warzone_status}）要回答的是「现在用的是哪一版、
 * 本地准备好没有、远端修订号是多少」。它不需要（也不该拿到）发布能力 —— 人工发布走的是
 * 发布进程里的同一个乐观锁入口，不从这个进程的会话通道进。用接口而不是直接依赖
 * {@link WarZoneGameModule} 还有一个直接好处：命令的格式化与分支可以在没有 gRPC、没有网络的用例里钉住。
 *
 * <p><b>谁会实现它</b>：{@link WarZoneGameModule}（生产路径）。用例可以给一个只返回固定值的实现。
 *
 * <p><b>异常语义</b>：{@link #revision()} / {@link #latest()} / {@link #effectiveAt(long)} 会真发 RPC，
 * 传输故障时<b>抛</b>（{@code StatusRuntimeException} 或 {@code IllegalStateException}）——
 * 不要把它们折成 {@link Optional#empty()}：那会让「发布服务连不上」显示成「还没发布」，
 * 而这两件事的处置完全不同（前者修网络，后者等发布）。
 *
 * <p><b>并发</b>：实现必须线程安全（管理命令在不同会话的 lane 上并行执行）。
 */
public interface WarZoneStatus {

    /** 用途（与发布侧一致）。 */
    String purpose();

    /** 远端当前修订号（乐观锁令牌；从未发布过是 0）。会发 RPC。 */
    long revision();

    /** 远端最新版本（可能还没生效）；从未发布过为空。会发 RPC。 */
    Optional<WarZoneSnapshot> latest();

    /** 远端 {@code atMs} 时刻生效的版本；那一刻没有覆盖版本时为空。会发 RPC。 */
    Optional<WarZoneSnapshot> effectiveAt(long atMs);

    /** 本地缓存的就绪判定（能回答 / 不能回答 + 为什么）。只读本地，不发 RPC。 */
    Readiness readiness(long atMs);

    /** 本地已加载的最大版本号；一份都没有返回 0。 */
    long loadedVersion();

    /** 成功刷新轮数。 */
    long refreshCount();

    /** 失败刷新轮数（持续增长说明发布服务或网络有问题，但角色仍在重试）。 */
    long failedRefreshCount();
}
