package com.zyd.game.gameserver.db.shard;

import java.util.List;

/**
 * <b>玩家分片的「单用户路由 + 全部分片列表」</b>：两者必须来自同一张映射。
 *
 * <h2>为什么需要它</h2>
 * 单用户读写走 {@link #targetOf(long)}，而「扫全部库」（离线统计、按时间筛选在线用户、
 * 全服补偿）需要知道<b>到底有哪些分片</b>。后者若用 {@code DbGroup.getDbs()} 或
 * 正则猜库名，就会出现第二套说法 —— 扫到单人读写不会用的库，或者漏掉一个区。
 * 本接口把两件事放在同一份 {@code UserDbRouteTable} 上：全量列表 = 单用户路由的并集。
 *
 * <h2>使用约定</h2>
 * <ul>
 *   <li>按用户读写：{@link #targetOf(long)} / {@link #databaseOf(long)}；</li>
 *   <li>按单元扫：{@link #targetIdsOfUnit(int)}（本机承载的单元）；</li>
 *   <li>全量扫：{@link #allTargetIds()}，调用方要自己决定扫哪些单元、失败怎么汇总；</li>
 *   <li><b>不要</b>再用 {@code DbGroup#getDbs()} 推导玩家分片 —— 那是另一套算法。</li>
 * </ul>
 *
 * <p><b>并发</b>：实现必须线程安全；路由表随拓扑热更整份替换。
 */
public interface UserShardCatalog extends UserShardRouter {

    /**
     * 某合服单元管辖的全部目标（{@code user_z*.table}，去重、升序）。
     *
     * @param unitId 合服单元 id
     * @return 不可变列表；单元未登记时为空列表
     */
    List<String> targetIdsOfUnit(int unitId);

    /**
     * 全部目标（{@code user_z*.table}，去重、升序）。
     *
     * @return 不可变列表；路由表为空时为空列表
     */
    @Override
    List<String> allTargetIds();
}
