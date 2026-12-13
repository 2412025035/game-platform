package com.zyd.game.gameserver.crossserver;

import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <b>本进程里那些跨服网关的登记处</b>：给业务与排障命令一个稳定的取用点。
 *
 * <p><b>为什么需要它</b>：网关由 {@code CrossServerGatewayExtension} 在引擎生命周期里创建，而使用者
 * （管理命令的处理器是 {@code AdminCommandDispatcher.HANDLERS} 里的一次性实例；业务处理器也在别的包里）
 * 拿不到那个扩展实例 —— {@code ServerContext} 只有注册监听器的方法，<b>没有「按类型取扩展」</b>
 * （2026-11-09 核对 {@code engine-api} 的 {@code ServerContext}）。所以「一个静态登记点」是当前唯一
 * 能用的取用方式，与 {@code WarZoneRuntime} / {@code UserHandler.instance} 同一套路。
 *
 * <p><b>为什么按用途分槽，而不是「只允许一个」</b>：战区模块一个进程只有一个用途（那是<b>服务</b>，
 * 两个模块会各自刷新）；而网关是<b>出站连接</b> —— 一个进程将来可能同时连多个跨服进程
 * （例如 GM 服连多个用途）。所以这里按 {@code purpose} 分槽：<b>同一用途只允许一个</b>
 * （两条通道连同一个对端只会让日志出现两份、连接数翻倍），不同用途可以共存。
 *
 * <p><b>为什么注销要按身份比对</b>：关服 / 热重启时可能先装了新网关、再关旧网关。无条件
 * {@code remove(purpose)} 会把<b>新</b>网关的登记抹掉，于是关服后业务查到的「未启用」，而进程其实还在跑
 * —— 与 {@code WarZoneRuntime.uninstall} 同一条理由。
 *
 * <p><b>它不负责关闭</b>：注销只是让使用者看不到；{@code close()} 仍由创建方
 * （{@code CrossServerGatewayExtension}）调用，且顺序是「先注销再关闭」（关的过程中不该还有人往里发请求）。
 *
 * <p><b>并发</b>：{@link ConcurrentHashMap} 的原子操作，无锁（本模块禁用 {@code synchronized}）。
 * 读取者要么看到网关、要么看到空，不会看到半个状态。
 */
public final class CrossServerRuntime {

    private static final ConcurrentHashMap<String, CrossServerGateway> GATEWAYS = new ConcurrentHashMap<>();

    private CrossServerRuntime() {
    }

    /**
     * 登记（启动成功后调用）。
     *
     * @throws IllegalStateException 这个用途已经登记过另一个网关
     */
    public static void install(CrossServerGateway gateway) {
        Objects.requireNonNull(gateway, "gateway");
        String purpose = gateway.purpose();
        CrossServerGateway previous = GATEWAYS.putIfAbsent(purpose, gateway);
        if (previous != null) {
            throw new IllegalStateException("用途「" + purpose + "」已经登记过一个跨服网关（" + previous
                    + "）：同一用途两条通道只会让连接数翻倍、日志出现两份，而没有任何一条报错");
        }
    }

    /**
     * 注销（关闭时调用）。只有登记的就是它时才清空。
     *
     * @param gateway 正在关闭的那个
     * @return {@code true} = 确实清掉了（本次关闭的是当前登记的那个）
     */
    public static boolean uninstall(CrossServerGateway gateway) {
        if (gateway == null) {
            return false;
        }
        return GATEWAYS.remove(gateway.purpose(), gateway);
    }

    /**
     * 取某个用途的网关；未配置或已关闭时为空。
     *
     * @param purpose 用途（与配置里的 {@code purpose} 一致）
     */
    public static Optional<CrossServerGateway> current(String purpose) {
        if (purpose == null || purpose.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(GATEWAYS.get(purpose));
    }

    /** 已登记的用途（诊断用；顺序不定）。 */
    public static Set<String> purposes() {
        return Set.copyOf(GATEWAYS.keySet());
    }
}
