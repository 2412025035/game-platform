package com.zyd.game.gameserver.warzone;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * <b>本进程里那个战区模块的登记处</b>：给管理命令（{@code warzone_status}）一个稳定的取用点。
 *
 * <p><b>为什么需要它</b>：模块由 {@code EngineRuntimeExtension} 在引擎生命周期里创建，
 * 而管理命令的处理器是<b>静态表里的一次性实例</b>（{@code AdminCommandDispatcher.HANDLERS}），
 * 两者之间没有构造期可传的引用。进程里同一个用途只有一个模块，所以「一个静态登记点」是符合事实的模型
 * —— 与仓库里 {@code UserHandler.instance} / {@code UserService.instance} 同一套路。
 *
 * <p><b>为什么登记的是读面 {@link WarZoneStatus} 而不是模块本体</b>：管理命令只需要读。
 * 登记成模块会让人以为「从这里能拿到发布能力」；而且用例可以登记一个替身来钉住命令的文本形状，
 * 不必起 gRPC。
 *
 * <p><b>为什么安装只允许一次</b>：一个进程里出现两个战区模块，症状是「两边各自刷新、日志出现两条
 * 不同的 loadedVersion」，而没有任何一条报错。所以第二次安装直接抛 —— 宁可启动期炸，
 * 也不要在运行期看两份数据。
 *
 * <p><b>为什么注销要按身份比对</b>：关服时可能先装了新模块、再关旧模块（热重启 / 测试样例）。
 * 无条件清空会把<b>新</b>模块的登记抹掉，于是关服后管理命令显示「未启用」，而进程其实还在跑。
 *
 * <p><b>并发</b>：{@link AtomicReference} 的 CAS，无锁；读取者要么看到模块、要么看到空，
 * 不会看到半个状态。本模块禁用 {@code synchronized}。
 */
public final class WarZoneRuntime {

    private static final AtomicReference<WarZoneStatus> CURRENT = new AtomicReference<>();

    private WarZoneRuntime() {
    }

    /**
     * 登记（启动成功后调用）。
     *
     * @throws IllegalStateException 已经登记过另一个
     */
    public static void install(WarZoneStatus status) {
        Objects.requireNonNull(status, "status");
        WarZoneStatus previous = CURRENT.compareAndExchange(null, status);
        if (previous != null) {
            throw new IllegalStateException("战区模块已经登记过（purpose=" + previous.purpose()
                    + "），一个进程只允许一个：两个模块会各自刷新，日志里出现两条不同的 loadedVersion 而没有任何报错");
        }
    }

    /**
     * 注销（关闭时调用）。只有登记的就是它时才清空。
     *
     * @param status 正在关闭的那个
     * @return {@code true} = 确实清掉了（本次关闭的是当前登记的那个）
     */
    public static boolean uninstall(WarZoneStatus status) {
        if (status == null) {
            return false;
        }
        return CURRENT.compareAndSet(status, null);
    }

    /** 当前登记的读面；未配置或已关闭时为空。 */
    public static Optional<WarZoneStatus> current() {
        return Optional.ofNullable(CURRENT.get());
    }
}
