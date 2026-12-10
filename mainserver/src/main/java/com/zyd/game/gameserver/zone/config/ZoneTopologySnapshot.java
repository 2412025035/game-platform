package com.zyd.game.gameserver.zone.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

/**
 * <b>全服拓扑的不可变快照</b>：某一轮加载成功后，把「区服配置 + 合服单元配置 + 合服重定向索引 +
 * 全部区服的开服时间」一次性装配成一份只读对象，由管理者用单个 {@code volatile} 引用整体替换。
 *
 * <p><b>为什么是"整份替换"而不是"原地更新"</b>：读方（登录、统计、GM）在任意时刻读，
 * 原地改会看到「一半老一半新」的组合 —— 例如区服名已经换了、它指向的合服单元还是旧的。
 * 整份替换保证读到的要么是上一轮、要么是这一轮。
 *
 * <p><b>为什么不再有 {@code ZoneSomeConfigUpdater}</b>：早先热更时"保留运行期对象、只换它手里的配置链接"
 * 要一份单独的 diff 记录（谁被保留、谁是新建），再用它把老对象上的引用改成新配置。
 * 快照替换之后这件事只剩一步：把保留下来的运行期对象的配置引用指向本快照里的那一份
 * （见 {@code ZoneRuntimeCoordinator} 的 {@code swapConfigs}），不需要第二个数据结构。
 *
 * <p><b>范围口径</b>：只装<b>本机</b>的区服（管理者先按 {@code LocalZoneMatcher} 过滤），
 * 因此 {@link #unitById(int)} 查不到的单元 = 本机不承载它。
 *
 * <p><b>并发</b>：构造完成后全部只读（内部 Map 均为不可变副本），可被任意线程共享。
 */
public final class ZoneTopologySnapshot {

    private static final ZoneTopologySnapshot EMPTY = new ZoneTopologySnapshot(
            Collections.<Integer, ZoneConfig>emptyMap(),
            Collections.<String, ZoneConfig>emptyMap(),
            Collections.<Integer, ZoneResourceConfig>emptyMap(),
            ZoneRedirectIndex.empty(),
            Collections.<Integer, Long>emptyMap(),
            UserDbRouteTable.empty(),
            NodeDirectory.empty(),
            Collections.<Integer, Integer>emptyMap(),
            Collections.<Integer, Integer>emptyMap());

    private final Map<Integer, ZoneConfig> zonesById;

    private final Map<String, ZoneConfig> zonesByName;

    private final Map<Integer, ZoneResourceConfig> unitsById;

    private final ZoneRedirectIndex redirectIndex;

    private final Map<Integer, Long> openTimesByZoneId;

    private final UserDbRouteTable userDbRouteTable;

    private final NodeDirectory nodeDirectory;

    /** 全量区号 → 合服单元（只含<b>启用中</b>的区服；已合服老区走 {@link #redirectIndex()}）。 */
    private final Map<Integer, Integer> zoneIdToUnitIdAll;

    /** 全量单元 id → 归属节点 id（{@code 0} = 还没回填）。 */
    private final Map<Integer, Integer> unitIdToNodeId;

    private ZoneTopologySnapshot(Map<Integer, ZoneConfig> zonesById,
                                 Map<String, ZoneConfig> zonesByName,
                                 Map<Integer, ZoneResourceConfig> unitsById,
                                 ZoneRedirectIndex redirectIndex,
                                 Map<Integer, Long> openTimesByZoneId,
                                 UserDbRouteTable userDbRouteTable,
                                 NodeDirectory nodeDirectory,
                                 Map<Integer, Integer> zoneIdToUnitIdAll,
                                 Map<Integer, Integer> unitIdToNodeId) {
        this.zonesById = zonesById;
        this.zonesByName = zonesByName;
        this.unitsById = unitsById;
        this.redirectIndex = redirectIndex;
        this.openTimesByZoneId = openTimesByZoneId;
        this.userDbRouteTable = userDbRouteTable;
        this.nodeDirectory = nodeDirectory;
        this.zoneIdToUnitIdAll = zoneIdToUnitIdAll;
        this.unitIdToNodeId = unitIdToNodeId;
    }

    /** 空快照（尚未成功加载过时使用）。 */
    public static ZoneTopologySnapshot empty() {
        return EMPTY;
    }

    /**
     * 装配一份快照（无节点目录；单测 / 单服部署用）。
     *
     * @param zones        本机区服配置（每个都必须已经挂好 {@code getResourceConfig()}）
     * @param mergeRecords 全量合服记录（用于建「老区号 → 目标单元」重定向索引）；可为 {@code null}
     * @param openTimes    全部区服的开服时间（<b>含已合掉的老区</b>）；可为 {@code null}
     * @throws IllegalStateException 某个区服配置没有挂合服单元（加载器的契约被违反）
     */
    public static ZoneTopologySnapshot of(List<ZoneConfig> zones, List<ZoneMergeRecord> mergeRecords,
                                          Map<Integer, Date> openTimes) {
        return of(zones, mergeRecords, openTimes, NodeDirectory.empty());
    }

    /**
     * 装配一份快照（含节点目录）。
     *
     * @param nodeDirectory 节点目录；{@code null} 视为空
     */
    public static ZoneTopologySnapshot of(List<ZoneConfig> zones, List<ZoneMergeRecord> mergeRecords,
                                          Map<Integer, Date> openTimes, NodeDirectory nodeDirectory) {
        return of(zones, mergeRecords, openTimes, nodeDirectory, null, null);
    }

    /**
     * 装配一份快照（含<b>跨进程</b>的「区号 → 单元」「单元 → 节点」全局视图）。
     *
     * <p><b>为什么需要全局视图</b>：{@code zones} / {@code units} 只含<b>本机</b>承载的部分
     * （管理者先按 {@code LocalZoneMatcher} 过滤）。但「这个玩家在哪个进程」必须能回答
     * <b>别的进程</b>承载的单元 —— 否则跨进程投递永远只能报 {@code UNKNOWN_LOCATION}。
     * 所以另给两张全量表：{@code ZoneId → ZoneResourceId}（含 {@code IsUsing=0} 的老区）与
     * {@code ZoneResourceId → NodeId}（全量单元）。
     *
     * @param zoneIdToUnitIdAll 启用中的区号 → 单元（不含停用/已合服老区，后者走重定向索引）；
     *                          {@code null} = 只用本机数据推导（单测 / 单进程部署）
     * @param unitIdToNodeId    全量单元 → 节点 id；{@code null} = 只用本机数据推导
     */
    public static ZoneTopologySnapshot of(List<ZoneConfig> zones, List<ZoneMergeRecord> mergeRecords,
                                          Map<Integer, Date> openTimes, NodeDirectory nodeDirectory,
                                          Map<Integer, Integer> zoneIdToUnitIdAll,
                                          Map<Integer, Integer> unitIdToNodeId) {
        Map<Integer, ZoneConfig> byId = new LinkedHashMap<Integer, ZoneConfig>();
        Map<String, ZoneConfig> byName = new HashMap<String, ZoneConfig>();
        Map<Integer, ZoneResourceConfig> units = new LinkedHashMap<Integer, ZoneResourceConfig>();
        if (zones != null) {
            for (ZoneConfig zone : zones) {
                ZoneResourceConfig unit = zone.getResourceConfig();
                if (unit == null) {
                    throw new IllegalStateException("<ZoneTopologySnapshot> 区服配置没有挂合服单元：zoneId="
                            + zone.getZoneId() + "（配置来源必须在返回前挂好）");
                }
                byId.put(zone.getZoneId(), zone);
                byName.put(zone.getName(), zone);
                units.put(unit.getZoneResourceId(), unit);
            }
        }
        List<ZoneMergeRecord> records = mergeRecords == null
                ? Collections.<ZoneMergeRecord>emptyList() : mergeRecords;
        ZoneRedirectIndex redirectIndex = ZoneRedirectIndex.of(records);
        return new ZoneTopologySnapshot(
                Collections.unmodifiableMap(byId),
                Collections.unmodifiableMap(byName),
                Collections.unmodifiableMap(units),
                redirectIndex,
                toEpochMillisMap(openTimes),
                buildUserDbRouteTable(byId.values(), units.values(), records, redirectIndex),
                nodeDirectory == null ? NodeDirectory.empty() : nodeDirectory,
                buildZoneToUnit(byId, zoneIdToUnitIdAll),
                buildUnitToNode(units, unitIdToNodeId));
    }

    /**
     * 全量「区号 → 单元」：来源给了就用来源（含已合服老区与别的进程的区），
     * 没给就退化成「只有本机活着的区服」—— 单进程部署 / 单测正是这个形态。
     */
    private static Map<Integer, Integer> buildZoneToUnit(Map<Integer, ZoneConfig> localZones,
                                                         Map<Integer, Integer> source) {
        if (source != null && !source.isEmpty()) {
            return copyPositivePairs(source);
        }
        Map<Integer, Integer> result = new HashMap<Integer, Integer>(localZones.size());
        for (ZoneConfig zone : localZones.values()) {
            result.put(Integer.valueOf(zone.getZoneId()), Integer.valueOf(zone.getZoneResourceId()));
        }
        return Collections.unmodifiableMap(result);
    }

    /** 全量「单元 → 节点」：同上，没给来源时只用本机单元。 */
    private static Map<Integer, Integer> buildUnitToNode(Map<Integer, ZoneResourceConfig> localUnits,
                                                         Map<Integer, Integer> source) {
        if (source != null && !source.isEmpty()) {
            return copyPositivePairs(source);
        }
        Map<Integer, Integer> result = new HashMap<Integer, Integer>(localUnits.size());
        for (ZoneResourceConfig unit : localUnits.values()) {
            result.put(Integer.valueOf(unit.getZoneResourceId()), Integer.valueOf(unit.getNodeId()));
        }
        return Collections.unmodifiableMap(result);
    }

    /** 拷贝并丢掉 null 键 / null 值（配置来源可能来自 Map.of 以外的实现）。 */
    private static Map<Integer, Integer> copyPositivePairs(Map<Integer, Integer> source) {
        Map<Integer, Integer> result = new HashMap<Integer, Integer>(source.size());
        for (Map.Entry<Integer, Integer> entry : source.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(result);
    }

    /**
     * 装配「原始区号 → 玩家资产库」的唯一真源。
     *
     * <p><b>键集合为什么是「活着 + 已合掉」</b>：合服后玩家表 0 迁移，老区玩家仍然在线，
     * 它的 {@code originZoneId} 必须还能查到 {@code user_z<originZoneId>}。
     * 老区号只存在于合服记录的 {@code fromZoneIdList} 里（那些区服行已经 {@code IsUsing=0}、不再加载）。
     *
     * <p><b>老区归哪个单元</b>：走 {@link ZoneRedirectIndex#targetResourceIdOf(int)} 沿单元链走到最终单元
     * （多级合服 A→B→C 时落到 C）。只登记<b>本快照里存在的单元</b> —— 别的进程承载的单元不归本机管，
     * 它的玩家库也不该出现在本机的全库列表里。
     *
     * <p><b>为什么活着的区服不参与重定向</b>：它本来就属于自己那个单元；若也按合服记录去算，
     * 万一配置里留着历史记录，同一个区号会同时出现在两个单元的全库列表里（扫库会重复扫）。
     *
     * <p><b>显式别名从哪来</b>：{@link ZoneConfig#getUserDbAlias()}（资源库 {@code ZoneConfig.UserDbAlias}）。
     * 只有活着的区服行带这个值；老区号没有自己的行，所以它们只能按默认命名
     * {@code user_z<老区号>} —— 这正是「合服 0 迁移」的含义：老区玩家的库名不随合服改变。
     */
    private static UserDbRouteTable buildUserDbRouteTable(Iterable<ZoneConfig> zones,
                                                          Iterable<ZoneResourceConfig> units,
                                                          List<ZoneMergeRecord> records,
                                                          ZoneRedirectIndex redirectIndex) {
        Set<Integer> aliveZoneIds = new LinkedHashSet<Integer>();
        Map<Integer, String> explicitOverrides = new LinkedHashMap<Integer, String>();
        for (ZoneConfig zone : zones) {
            aliveZoneIds.add(Integer.valueOf(zone.getZoneId()));
            String alias = zone.getUserDbAlias();
            if (alias != null) {
                explicitOverrides.put(Integer.valueOf(zone.getZoneId()), alias);
            }
        }
        Map<Integer, Set<Integer>> unitToOriginZoneIds = new LinkedHashMap<Integer, Set<Integer>>();
        for (ZoneResourceConfig unit : units) {
            Set<Integer> zoneIds = unitToOriginZoneIds.get(Integer.valueOf(unit.getZoneResourceId()));
            if (zoneIds == null) {
                zoneIds = new LinkedHashSet<Integer>();
                unitToOriginZoneIds.put(Integer.valueOf(unit.getZoneResourceId()), zoneIds);
            }
            zoneIds.addAll(unit.getZoneIdList());
        }
        Set<Integer> allZoneIds = new LinkedHashSet<Integer>(aliveZoneIds);
        for (ZoneMergeRecord record : records) {
            if (record != null) {
                allZoneIds.addAll(record.fromZoneIdList);
            }
        }
        for (Integer zoneId : allZoneIds) {
            if (zoneId == null || aliveZoneIds.contains(zoneId)) {
                continue;
            }
            OptionalInt targetUnitId = redirectIndex.targetResourceIdOf(zoneId.intValue());
            if (!targetUnitId.isPresent()) {
                continue;
            }
            Set<Integer> unitZoneIds = unitToOriginZoneIds.get(Integer.valueOf(targetUnitId.getAsInt()));
            if (unitZoneIds != null) {
                unitZoneIds.add(zoneId);
            }
        }
        return UserDbRouteTable.of(explicitOverrides, allZoneIds, unitToOriginZoneIds);
    }

    /** 本机区服配置；按 {@code zoneId} 升序（装配时按入参顺序，管理者传入的是已排序列表）。 */
    public Map<Integer, ZoneConfig> zonesById() {
        return zonesById;
    }

    /** 本机区服配置（按 id 升序的列表视图）。 */
    public List<ZoneConfig> zoneList() {
        return Collections.unmodifiableList(new ArrayList<ZoneConfig>(zonesById.values()));
    }

    /** 本机承载的合服单元配置。 */
    public Map<Integer, ZoneResourceConfig> unitsById() {
        return unitsById;
    }

    public ZoneConfig zoneById(int zoneId) {
        return zonesById.get(Integer.valueOf(zoneId));
    }

    /** 按区服名查配置（名字是配置里的唯一键，重复名字以最后一次装配为准）。 */
    public ZoneConfig zoneByName(String zoneName) {
        return zoneName == null ? null : zonesByName.get(zoneName);
    }

    public ZoneResourceConfig unitById(int zoneResourceId) {
        return unitsById.get(Integer.valueOf(zoneResourceId));
    }

    public Set<String> zoneNames() {
        return zonesByName.keySet();
    }

    public int zoneCount() {
        return zonesById.size();
    }

    public int unitCount() {
        return unitsById.size();
    }

    /** 合服重定向索引（老区号 → 目标单元）。 */
    public ZoneRedirectIndex redirectIndex() {
        return redirectIndex;
    }

    /**
     * 「区号 → 合服单元」的<b>全局口径</b>：活着的区查 {@code 区号 → 单元}，
     * 已被合掉的老区查 {@link #redirectIndex()} 沿合服链走到最终单元。
     *
     * <p>这是区服级数据路由（{@code zone_u<unitId>}）与玩家路由共用的一步；
     * 玩家侧只是多了一次「id → 原始区号」的解码（{@link ZoneUserIdCodec#originZoneIdOf(long)}）。
     * 把这一步抽出来，是为了让「按区服」和「按玩家」不会各写一套重定向规则。
     *
     * @return 单元 id；区号非法、未登记且没有重定向时为空
     */
    public OptionalInt unitIdOfZone(int zoneId) {
        if (zoneId <= 0) {
            return OptionalInt.empty();
        }
        Integer unitId = zoneIdToUnitIdAll.get(Integer.valueOf(zoneId));
        if (unitId != null) {
            return OptionalInt.of(unitId.intValue());
        }
        return redirectIndex.targetResourceIdOf(zoneId);
    }

    /**
     * 「userId → 合服单元」的<b>本机口径</b>：只返回本机承载的单元（登录 / 本机路由用）。
     *
     * <p><b>两步，没有第三套说法</b>：
     * <ol>
     *   <li>原始区号由 id 的十进制前缀直接解出（{@link ZoneUserIdCodec#originZoneIdOf(long)}）；</li>
     *   <li>活着的区服查 {@code 区号 → 单元}；已被合掉的老区查 {@link #redirectIndex()} 沿合服链走到最终单元。</li>
     * </ol>
     *
     * <p><b>只返回本机承载的单元</b>：目标单元不在 {@link #unitsById()} 里时返回空 ——
     * 别的进程承载的单元不归本机管，把它当成"查到"会让调用方接着去取一个本机没有的库。
     * 需要跨进程口径时用 {@link #unitIdOfUserAnywhere(long)}。
     *
     * <p><b>非法 / 未知 id 返回空而不是抛</b>：调用方（{@code ZoneService}）原有语义是
     * "查不到 → 返回默认值 / null / mayNotExist"，抛异常会把一次查询升级成登录失败。
     */
    public OptionalInt unitIdOfUser(long userId) {
        OptionalInt unitId = unitIdOfUserAnywhere(userId);
        if (unitId.isEmpty()) {
            return OptionalInt.empty();
        }
        return unitsById.containsKey(Integer.valueOf(unitId.getAsInt())) ? unitId : OptionalInt.empty();
    }

    /**
     * 「userId → 合服单元」的<b>全局口径</b>：<b>不</b>限定本机承载，跨进程投递用它。
     *
     * <p>与 {@link #unitIdOfUser(long)} 的唯一差别是不做「本机单元」过滤 —— 目标可能是别的进程的单元，
     * 而调用方（{@code peer.ZoneUserCallRouter}）接下来要的是它的 {@code nodeId}，
     * 不是本机有没有它。
     *
     * @return 单元 id；非法 id / 区号未登记 / 没有合服重定向时为空
     */
    public OptionalInt unitIdOfUserAnywhere(long userId) {
        try {
            return unitIdOfZone(ZoneUserIdCodec.originZoneIdOf(userId));
        } catch (IllegalArgumentException invalidUserId) {
            return OptionalInt.empty();
        }
    }

    /**
     * 全量「单元 → 节点 id」的只读视图（{@code 0} = 还没回填）。
     *
     * <p><b>为什么需要它</b>：{@code unitsById()} 只有本机承载的单元，而路由与归属观测
     * 要回答「别的进程承载的单元归谁」。这份 map 在装配时已经拿到全量来源
     * （{@code ZoneConfigSource#loadUnitIdToNodeIdMap}），直接暴露只读视图即可，
     * 不必让调用方再查一次资源库。
     *
     * <p><b>为什么返回不可变视图</b>：快照本身承诺「构造后只读」；返回可变引用会让
     * 一次误写污染整份快照，且没有任何日志能定位。
     */
    public Map<Integer, Integer> unitIdToNodeId() {
        return unitIdToNodeId;
    }

    /**
     * 单元归属的节点 id（{@code ZoneResource.NodeId}）。
     *
     * @return 节点 id；单元未登记时为空。<b>{@code 0} 表示还没回填</b> —— 调用方必须当成
     *         「查不到地址」，不能当成一个真实节点。
     */
    public OptionalInt nodeIdOfUnit(int unitId) {
        Integer nodeId = unitIdToNodeId.get(Integer.valueOf(unitId));
        return nodeId == null ? OptionalInt.empty() : OptionalInt.of(nodeId.intValue());
    }

    /**
     * 玩家资产库路由的<b>唯一真源</b>（原始区号 → {@code user_z<originZoneId>}，含已合服老区）。
     *
     * <p>单人读写与「单元全库扫描」都必须走它：前者按 {@code userId} 反解区号再查，
     * 后者用 {@link UserDbRouteTable#userDbAliasesOfUnit(int)}。两处同源，才不会出现
     * 「扫库扫到一个单人读写永远不会用的库」这类漂移。
     */
    public UserDbRouteTable userDbRouteTable() {
        return userDbRouteTable;
    }

    /**
     * 节点目录（{@code nodeId → 对外地址}）。
     *
     * <p><b>用途</b>：归属判断改成 {@code ZoneResource.NodeId} 之后，nodeId 本身不带地址；
     * 「登录时把客户端引到哪个 host:port」「跨进程投递问哪个 peer」都从这里查。
     * 查不到时调用方应当返回"不存在"，<b>不要</b>猜一个地址。
     */
    public NodeDirectory nodeDirectory() {
        return nodeDirectory;
    }

    /** 某个区服的开服时间（<b>含已合掉的老区</b>）；查不到返回 {@code null}。 */
    public Date openTimeOf(int zoneId) {
        Long ms = openTimesByZoneId.get(Integer.valueOf(zoneId));
        return ms == null ? null : new Date(ms.longValue());
    }

    /** 某个区服的开服天数（含已合掉的老区），口径同 {@link ZoneOpenDays}；查不到返回 0。 */
    public int openDaysOf(int zoneId, long nowMs) {
        Long ms = openTimesByZoneId.get(Integer.valueOf(zoneId));
        return ms == null ? 0 : ZoneOpenDays.between(ms.longValue(), nowMs);
    }

    private static Map<Integer, Long> toEpochMillisMap(Map<Integer, Date> source) {
        if (source == null || source.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<Integer, Long> result = new HashMap<Integer, Long>(source.size());
        for (Map.Entry<Integer, Date> entry : source.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                result.put(entry.getKey(), Long.valueOf(entry.getValue().getTime()));
            }
        }
        return Collections.unmodifiableMap(result);
    }

    @Override
    public String toString() {
        return "ZoneTopologySnapshot[zones=" + zonesById.keySet()
                + ", units=" + unitsById.keySet()
                + ", redirectEntries=" + redirectIndex.size() + ']';
    }
}
