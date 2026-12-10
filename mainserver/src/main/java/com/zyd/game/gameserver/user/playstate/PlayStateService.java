package com.zyd.game.gameserver.user.playstate;

/**
 * <b>状态查询入口</b>：{@code PlayStateService.instance.getUserPlayStates(userId)}。
 *
 * <p><b>为什么是静态单例</b>：调用点（登录参数校验、用户服务）在构造期拿不到组合根，
 * 而它本身无状态（只有一个 {@link PlayStateRowSource}）。这与本模块其它 {@code *Service.instance}
 * 一致。<b>代价</b>：用例里要测"生效判定"请直接用 {@link OwnerPlayStates} + 假
 * {@link PlayStateRowSource}，不要经这个单例（否则会拉起 {@code DbManager}）。
 *
 * <p><b>只保留查询</b>：外部实现还有加/减/永久/清除与操作日志（{@code PlayStateDAO} 的写路径），
 * 那是 GM 后台的能力。平台内一处都没用，所以<b>不搬</b> —— 需要时再加，加了就要有用例。
 *
 * <p><b>并发</b>：无状态，可共享；每次调用返回一个新的 {@link OwnerPlayStates}（各自独立节流）。
 */
public final class PlayStateService {

    public static final PlayStateService instance = new PlayStateService();

    private final PlayStateRowSource rowSource;

    PlayStateService(PlayStateRowSource rowSource) {
        this.rowSource = rowSource;
    }

    private PlayStateService() {
        this(new JdbcPlayStateRowSource());
    }

    /** 某个玩家的状态集合（首次读取才查库，之后 5 秒节流）。 */
    public OwnerPlayStates getUserPlayStates(long userId) {
        return new OwnerPlayStates(userId, rowSource);
    }
}