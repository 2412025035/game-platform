package com.zyd.game.crossserver;

import java.util.LinkedHashMap;
import java.util.Map;

import com.zyd.game.rpc.crossserver.CrossServerHandler;

/**
 * 一个玩法模块的登记入口：声明 purpose、生命周期类型、操作名与单元工厂。
 *
 * <p><b>为什么操作名要由模块自己登记，而不是宿主扫描注解</b>：扫描注解会在打包/裁剪之后静默少几个，
 * 而「少一个操作」的表现是运行期 {@code UNSUPPORTED}（客户端看起来像「对端没这个功能」）。
 * 显式登记让缺件在启动时就可见（宿主可以断言登记表非空）。
 *
 * <p><b>为什么一个模块只对应一个 purpose</b>：承载方案、租约、Actor 额度都是按 purpose 划的；
 * 一个模块服务两个 purpose 会让「换期只影响其中一个」这种操作无法表达。
 */
public interface CrossFeatureModule {

    /** 用途（配置数据，不是枚举；一个模块一个）。 */
    String purpose();

    /** 生命周期类型。 */
    FeatureLifecycleType lifecycleType();

    /**
     * 登记本模块支持的操作名（与调用方 {@code @PeerContract} 生成的名字一致）。
     *
     * @return 操作名 → 处理器（宿主会把它包进带路由的互调处理器）
     */
    Map<String, CrossServerHandler> operations();

    /**
     * 为一个逻辑战区创建单元（宿主在获得租约时调用）。
     *
     * <p>同一 {@code (snapshotVersion, groupIndex)} 只会被创建一次；卸载后若再次获得租约
     * （例如故障切回），宿主会重新调用本方法。
     */
    WarZoneUnit createUnit(WarZoneUnitContext context);
}
