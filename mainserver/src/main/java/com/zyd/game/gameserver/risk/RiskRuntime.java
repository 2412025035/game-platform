package com.zyd.game.gameserver.risk;

import java.util.Map;
import java.util.Set;
import com.zyd.game.risk.Feature;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskSnapshot;
import com.zyd.game.risk.RiskWhitelist;

/**
 * <b>风控状态的进程级持有者</b>：启动期由组合根安装，运行期只读。
 *
 * <h2>为什么需要它</h2>
 * 守卫（分发器）与模块入口（如邮箱领取）都要读「当前档位」和「被禁用模块」，
 * 但它们是不同的对象、在不同的调用点。把状态放在一个进程级只读入口，
 * 两边读同一份数据，且不需要互相持有引用。
 *
 * <h2>谁来写</h2>
 * 真正算分的是独立的风控服务；它把结果写进缓存后，由缓存刷新任务调用
 * {@link #apply}。本类不做 IO，只保存不可变快照（{@code volatile} 整体替换）。
 *
 * <h2>默认值</h2>
 * 未安装时：档位 L0、无禁用模块、无白名单 —— 等于风控完全放行，
 * 保证「风控没起来」不影响游戏。
 *
 * <p><b>并发</b>：两个引用都是 {@code volatile}，读无锁；更新整体替换，读者永远看到一致快照。
 */
public final class RiskRuntime {

    /** 按玩家 id 取档位。 */
    @FunctionalInterface
    public interface LevelLookup {
        RiskLevel levelOf(long userId);
    }

    private static volatile LevelLookup levelLookup = userId -> RiskLevel.L0_NORMAL;

    private static volatile Map<Long, RiskLevel> localLevels = Map.of();

    private static volatile Set<Feature> disabledFeatures = Set.of();

    private static volatile RiskWhitelist whitelist = RiskWhitelist.EMPTY;

    private static volatile RiskSnapshot currentSnapshot = RiskSnapshot.EMPTY;

    private RiskRuntime() {
    }

    /**
     * 安装档位来源（启动期一次）。
     *
     * @param lookup 档位查询；{@code null} 恢复默认（全部 L0）
     */
    public static void installLevelLookup(LevelLookup lookup) {
        levelLookup = lookup == null ? userId -> RiskLevel.L0_NORMAL : lookup;
    }

    /** 当前档位（未安装时为 L0）。实现必须快速且线程安全。 */
    public static RiskLevel levelOf(long userId) {
        RiskLevel remote = levelLookup.levelOf(userId);
        RiskLevel local = localLevels.get(userId);
        if (local == null) {
            return remote == null ? RiskLevel.L0_NORMAL : remote;
        }
        if (remote == null) {
            return local;
        }
        // 取较高者：本地只能说「更可疑」，不能把服务下发的封禁降回去。
        return local.ordinal() > remote.ordinal() ? local : remote;
    }

    /**
     * 某实体（账号 / 设备 / IP / 联盟）的档位；不在快照里即 L0。
     *
     * <p>实体维度没有本地评分叠加：本地评分只产出玩家维度（{@link #updateLocalLevels}），
     * 实体档位一律来自风控服务下发的快照。
     *
     * @param type 实体类型短码（与 {@code RiskEntitySignal} 一致：{@code a}/{@code d}/{@code i}/{@code g}）
     * @param id   实体 id
     */
    public static RiskLevel levelOf(String type, String id) {
        return currentSnapshot.levelOf(type, id);
    }

    /**
     * 整体替换本地评分的档位（评分任务调用）。
     *
     * <p>只放本地算出的 {@code <= L3} 的档位：更高档必须来自风控服务与人工确认。
     *
     * @param levels 玩家 id → 档位；{@code null} 清空
     */
    public static void updateLocalLevels(Map<Long, RiskLevel> levels) {
        localLevels = levels == null ? Map.of() : Map.copyOf(levels);
    }

    /** 当前本地评分的档位（运维与用例）。 */
    public static Map<Long, RiskLevel> localLevels() {
        return localLevels;
    }

    /** 整体替换被禁用模块（风控服务下发；空集 = 全部启用）。 */
    public static void updateDisabledFeatures(Set<Feature> features) {
        disabledFeatures = features == null ? Set.of() : Set.copyOf(features);
    }

    /** 当前被禁用的模块。 */
    public static Set<Feature> disabledFeatures() {
        return disabledFeatures;
    }

    /** 整体替换白名单。 */
    public static void updateWhitelist(RiskWhitelist newWhitelist) {
        whitelist = newWhitelist == null ? RiskWhitelist.EMPTY : newWhitelist;
    }

    /** 当前白名单。 */
    public static RiskWhitelist whitelist() {
        return whitelist;
    }

    /**
     * 发布一份完整快照（缓存刷新任务调用）：三个字段一次替换。
     *
     * <p><b>为什么整体发布而不是逐字段更新</b>：分三次写会让读路径短暂看到
     * 「新档位 + 旧禁用模块」这种从未存在过的组合。
     *
     * @param snapshot 新快照；{@code null} 视为全放行
     */
    public static void apply(RiskSnapshot snapshot) {
        RiskSnapshot effective = snapshot == null ? RiskSnapshot.EMPTY : snapshot;
        // 先替换快照引用，再由它派生各读入口：读路径始终看到同一份一致数据。
        currentSnapshot = effective;
        levelLookup = effective::levelOf;
        disabledFeatures = effective.disabledFeatures();
        whitelist = effective.whitelist();
    }

    /** 当前完整快照（运维与用例）。 */
    public static RiskSnapshot snapshot() {
        return currentSnapshot;
    }

    /** 恢复默认（关服/用例）。 */
    public static void reset() {
        currentSnapshot = RiskSnapshot.EMPTY;
        levelLookup = userId -> RiskLevel.L0_NORMAL;
        localLevels = Map.of();
        disabledFeatures = Set.of();
        whitelist = RiskWhitelist.EMPTY;
    }
}
