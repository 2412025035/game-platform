package com.zyd.game.gameserver.zone.config;

import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * <b>区服配置来源</b>（端口）：管理者只需要"给我一份当前应该存在的区服配置"。
 *
 * <p><b>为什么不让管理者直接 new {@link ZoneLoader}</b>：{@code ZoneLoader} 要 {@code Db}，
 * 而管理者的差异计算、生命周期、热更全部与数据库无关。用这个端口，用例可以喂假配置，
 * 不必连库、也不必启动 {@code DbManager}。
 *
 * <p><b>契约</b>：返回的每个 {@link ZoneConfig} 必须已经挂好 {@code getResourceConfig()}
 * （管理者靠它算"哪些单元需要建"）；失败必须抛，<b>不允许返回空列表冒充"配置是空的"</b> ——
 * 后者会让一次连库失败变成"所有区服被销毁"。
 *
 * <p><b>并发</b>：实现必须可被调度线程与热更线程调用。
 */
@FunctionalInterface
public interface ZoneConfigSource {

    /**
     * @param ignoreNotUsing {@code true} 时跳过 {@code IsUsing=0} 的区服（管理者用这个口径：
     *                       停用的服不该被建出来）
     */
    List<ZoneConfig> loadZoneConfigList(boolean ignoreNotUsing);

    /**
     * 全量合服记录（按 {@code RecordDateTime} 升序），用于建「老区号 → 目标单元」重定向索引。
     *
     * <p><b>默认返回空列表</b>：合服重定向是可选能力，测试替身/单服部署不提供记录时按
     * 「没有合服」处理即可，不必强制每个实现都实现它。
     *
     * @return 合服记录；没有时返回空列表（不要返回 {@code null}）
     */
    default List<ZoneMergeRecord> loadZoneMergeRecordList() {
        return java.util.Collections.emptyList();
    }

    /**
     * 全部区服（<b>含 {@code IsUsing=0} 的已合服老区</b>）的开服时间，用于按「玩家原始区」算开服天数。
     *
     * <p><b>为什么单独一份</b>：{@link #loadZoneConfigList(boolean)} 在管理者口径下会跳过停用的服，
     * 于是老区一旦被合掉，运行期就查不到它的开服时间 —— 而开服类循环活动的基准应该是
     * 「玩家自己从哪个区注册」，不是「现在并到了哪个单元」。这份映射让老区的开服时间一直可查。
     *
     * <p><b>默认空</b>：这不是区服加载的必需项；测试替身 / 单服部署不提供时按「查不到」处理。
     *
     * @return {@code zoneId → 开服时间}；没有时返回空 Map（不要返回 {@code null}）
     */
    default Map<Integer, Date> loadZoneOpenTimeMap() {
        return Collections.emptyMap();
    }

    /**
     * 节点目录（{@code nodeId → 对外地址}）。
     *
     * <p><b>默认空</b>：单测替身 / 单服部署不需要跨进程地址。生产实现（{@code ZoneLoader}）读
     * 资源库 {@code nodeconfig}；为空时「按 userId 找对端地址」这类能力会返回"不存在"，
     * 而不是猜一个地址。
     *
     * @return 节点目录；没有时返回 {@link NodeDirectory#empty()}（不要返回 {@code null}）
     */
    default NodeDirectory loadNodeDirectory() {
        return NodeDirectory.empty();
    }

    /**
     * <b>跨进程</b>的「区号 → 合服单元」（只含<b>启用中</b>的区服，含别的进程承载的）。
     *
     * <p><b>为什么要全量</b>：跨进程投递必须能回答「这个玩家在哪个进程」，而
     * {@link #loadZoneConfigList(boolean)} 只给本机承载的区服。
     *
     * <p><b>为什么不含 {@code IsUsing=0}</b>：已合服老区由合服重定向索引回答；而「停用但没被合服」
     * 的区号不该能被路由（它的玩家登录本来就会被拒绝）。两者合并后才是完整的「userId → 单元」。
     *
     * <p><b>默认空</b>：单测替身 / 单进程部署不提供时，快照退化成「只有本机区服」的视图 ——
     * 本机玩家照样能路由，跨进程目标会被报成 {@code UNKNOWN_LOCATION}（而不是猜一个节点）。
     *
     * @return {@code ZoneId → ZoneResourceId}；没有时返回空 Map（不要返回 {@code null}）
     */
    default Map<Integer, Integer> loadZoneIdToUnitIdMap() {
        return Collections.emptyMap();
    }

    /**
     * <b>全量</b>「合服单元 → 归属节点」（{@code ZoneResource.NodeId}，跨进程）。
     *
     * <p><b>默认空</b>：理由同 {@link #loadZoneIdToUnitIdMap()}。{@code NodeId=0} 表示还没回填，
     * 消费方必须把它当成「查不到地址」，不能当成一个真实节点。
     *
     * @return {@code ZoneResourceId → NodeId}；没有时返回空 Map（不要返回 {@code null}）
     */
    default Map<Integer, Integer> loadUnitIdToNodeIdMap() {
        return Collections.emptyMap();
    }
}