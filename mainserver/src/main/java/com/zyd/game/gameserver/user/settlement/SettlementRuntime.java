package com.zyd.game.gameserver.user.settlement;

import java.util.Optional;

/**
 * <b>结算入账的进程级持有者</b>：启动期由 {@code ItemStoreExtension} 装（它持有玩家分片路由），
 * 关闭期拆；入站操作 {@code user.settlement.apply} 按调用时解析。
 *
 * <h2>为什么需要它</h2>
 * 入站操作在 {@code PeerExtension.init()} 里登记，而它要用的分片路由属于物品库配置
 * （{@code ItemStoreExtension} 装配，yaml 里更早）。登记时把服务引用绑死，会把
 * 「谁先初始化」变成隐性前置条件；每次调用解析则可缺失时如实回「不可用」。
 *
 * <p><b>并发</b>：{@code volatile} 字段；安装 / 拆除在启动与关闭线程上各一次，读路径无锁。
 */
public final class SettlementRuntime {

    private static volatile SettlementService service;

    private SettlementRuntime() {
    }

    /**
     * 安装（启动链调用一次）。
     *
     * @throws IllegalArgumentException 为 null
     * @throws IllegalStateException    已经装过
     */
    public static void install(SettlementService settlementService) {
        if (settlementService == null) {
            throw new IllegalArgumentException("settlementService 不能为 null：没装配就不要安装");
        }
        if (service != null) {
            throw new IllegalStateException("<SettlementRuntime> 已经安装过：结算服务是进程级单例，"
                    + "重复安装说明有人绕过了 ItemStoreExtension 的生命周期");
        }
        service = settlementService;
    }

    /** 拆除（幂等）。 */
    public static void uninstall() {
        service = null;
    }

    /** @return 服务；未装配时为空 */
    public static Optional<SettlementService> service() {
        return Optional.ofNullable(service);
    }
}
