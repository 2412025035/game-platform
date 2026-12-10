package com.zyd.game.gameserver.zone.config;

import com.zyd.game.redis.RedisManager;
import com.zyd.game.redis.RedisNode;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>合服单元配置</b>（资源库 {@code zoneunit} 表一行 + 该单元的合服记录）。
 * <p>
 * <b>命名（2026-12-10 统一）</b>：Java 类、DB 表、列都用 {@code unit} 一套词 ——
 * 类 {@code ZoneUnitConfig} / 表 {@code zoneunit} / 列 {@code ZoneUnitId}，
 * 与 {@code UnitPlacement} / {@code game_unit_lease} / {@code unitId} 一致。
 * 历史名 {@code ZoneResource} / {@code ZoneResourceId} 已全仓清除；
 * 已有库执行 {@code db/history/2026-12-10/99-rename-zone-resource-to-zone-unit.sql}。
 *
 * <p><b>它回答两个问题</b>：这个单元用哪个区服库（{@link #getZoneDbName()}，取库走
 * {@code zone.storage.ZoneShardRouter}）、用哪些 Redis 节点
 * （{@link #getRedisNode(String)}）、哪些合服单元并进了它（{@link #getZoneMergeRecordList()}）。
 * <b>玩家库</b>不再由本类回答 —— 唯一真源是 {@code UserDbRouteTable}（挂在
 * {@code ZoneTopologySnapshot} 上），本类只负责"这个 userId 是否属于本单元"
 * （{@link #isUserInZone(long)}）。
 *
 * <p><b>两条照抄外部实现的口径（改了就静默出错）</b>：
 * <ul>
 *   <li><b>日志库名由库名替换得到</b>：{@code zone → zonelog}、{@code user → userlog}。
 *       这是命名约定，不是配置项；改约定要同步改库名，否则日志写到一个不存在的库；</li>
 *   <li><b>Redis 节点按"用途"查</b>：配置里写的是 {@code 用途_节点名}（如 {@code cache_redis1}），
 *       按第一个下划线前的前缀建立"用途 → 节点名"映射；查不到用途<b>抛</b>（不是返回 null）。</li>
 * </ul>
 *
 * <p><b>归属判定口径（2026-12-02 起）</b>：玩家 id 自带十进制区号前缀
 * （{@code userId = originZoneId * 10_000_000 + seq}），所以"是否属于本单元"= 该原始区号
 * 要么是本单元活着的区服，要么是合服记录里并入本单元的老区。不再读 {@code UserIdRanges}
 * 区间列 —— 那一列与"玩家永远落 {@code user_z<originZoneId>}"的新模型是两套说法。
 *
 * <p><b>与运行期对象的关系</b>：本类是配置，{@code ZoneUnit} 是运行期对象（在线用户、服级变量）。
 * 热更时本类整体替换；运行期对象只在 {@link #isStructurallyConsistent(ZoneUnitConfig)} 为 {@code false} 时重建。
 *
 * <p><b>并发</b>：字段在构造期写入、之后只读（{@code zoneConfigList} 是 {@code volatile}，
 * 因为加载器先建单元再回填区服）。读路径不加锁。
 */
public final class ZoneUnitConfig implements Serializable {

    private static final long serialVersionUID = 3906906223332738789L;

    private final int zoneUnitId;

    private final int nodeId;

    private final String zoneDbName;

    private final List<String> redisNodeNameList;

    /** 用途（节点名第一个下划线前的前缀）→ 节点名。 */
    private final Map<String, String> redisNodeTypeNameMap;

    /**
     * 合服记录里"已并入本单元的老区号"。
     *
     * <p><b>构造期固化</b>：合服记录是 final 的，把它展开成集合后 {@link #isUserInZone(long)}
     * 不必每次遍历记录列表（那是登录热路径）。活着的区服不在这个集合里 —— 它们走
     * {@code zoneIdList}（加载器回填，可能晚于构造）。
     */
    private final Set<Integer> mergedAwayZoneIdSet;

    private final List<ZoneMergeRecord> zoneMergeRecordList;

    private final List<Integer> zoneIdList = new ArrayList<Integer>();

    private volatile List<ZoneConfig> zoneConfigList = new ArrayList<ZoneConfig>();

    /**
     * @param zoneUnitId 合服单元 id
     * @param zoneDbName     区服库名（同时是隔离域标识）
     * @param redisNodeNames 节点名列表（逗号分隔，名字形如 {@code 用途_节点}）
     * @param allMergeRecords 全量合服记录（本类只保留 {@code toZoneRId == 本单元} 的那些）
     */
    public ZoneUnitConfig(int zoneUnitId, String zoneDbName,
                              String redisNodeNames, List<ZoneMergeRecord> allMergeRecords) {
        this(zoneUnitId, zoneDbName, redisNodeNames, allMergeRecords, 0);
    }

    /**
     * @param nodeId 本单元归属的节点 id（{@code ZoneUnit.NodeId}，&gt; 0）。
     *               <b>归属判断的唯一依据</b>：同一个单元只可能属于一个节点 ——
     *               这正是「同单元拆进程」在 schema 层被杜绝的地方。
     *               0 表示「还没回填」，这种单元不会被视为任何节点的本地区服（fail-closed）。
     */
    public ZoneUnitConfig(int zoneUnitId, String zoneDbName,
                              String redisNodeNames, List<ZoneMergeRecord> allMergeRecords, int nodeId) {
        this.zoneUnitId = zoneUnitId;
        this.nodeId = nodeId;
        this.zoneDbName = zoneDbName;
        this.redisNodeNameList = parseDistinctTrimmed(redisNodeNames, ",");
        this.redisNodeTypeNameMap = buildRedisNodeTypeNameMap(this.redisNodeNameList);
        this.zoneMergeRecordList = filterMergeRecords(zoneUnitId, allMergeRecords);
        this.mergedAwayZoneIdSet = collectMergedAwayZoneIds(this.zoneMergeRecordList);
    }

    private static Set<Integer> collectMergedAwayZoneIds(List<ZoneMergeRecord> records) {
        if (records.isEmpty()) {
            return Collections.emptySet();
        }
        Set<Integer> result = new HashSet<Integer>();
        for (ZoneMergeRecord record : records) {
            for (Integer fromZoneId : record.fromZoneIdList) {
                if (fromZoneId != null) {
                    result.add(fromZoneId);
                }
            }
        }
        return Collections.unmodifiableSet(result);
    }

    private static List<ZoneMergeRecord> filterMergeRecords(int zoneUnitId, List<ZoneMergeRecord> all) {
        if (all == null || all.isEmpty()) {
            return Collections.emptyList();
        }
        List<ZoneMergeRecord> result = new ArrayList<ZoneMergeRecord>();
        for (ZoneMergeRecord record : all) {
            if (record != null && record.toZoneRId == zoneUnitId) {
                result.add(record);
            }
        }
        return Collections.unmodifiableList(result);
    }

    /**
     * 按分隔符拆分、去首尾空白、去重（保序）。
     *
     * <p>外部实现对用户库正则做了 trim + 去重，对 Redis 节点名只做了 trim + 去重（同样没有忽略空项）。
     * 这里统一成"trim + 去重、保留空项"——<b>空项在后续正则匹配/查节点时会立刻失败</b>，
     * 比静默丢掉更能暴露配置写错（例如结尾多一个逗号）。
     */
    static List<String> parseDistinctTrimmed(String text, String separator) {
        if (text == null || text.isEmpty()) {
            return Collections.emptyList();
        }
        String[] parts = text.split(separator);
        List<String> result = new ArrayList<String>(parts.length);
        for (String part : parts) {
            String trimmed = part.trim();
            if (!result.contains(trimmed)) {
                result.add(trimmed);
            }
        }
        return Collections.unmodifiableList(result);
    }

    private static Map<String, String> buildRedisNodeTypeNameMap(List<String> redisNodeNameList) {
        Map<String, String> result = new HashMap<String, String>(redisNodeNameList.size());
        for (String redisNodeName : redisNodeNameList) {
            int underscore = redisNodeName.indexOf('_');
            String type = underscore < 0 ? redisNodeName : redisNodeName.substring(0, underscore);
            result.put(type, redisNodeName);
        }
        return result;
    }

    /** 保护 {@code zoneIdList} 与 {@code zoneConfigList} 的成对更新与快照读取。 */
    private final ReentrantLock zoneListLock = new ReentrantLock();

    /** 加载器回填：把该单元下的一个区服配置挂上来（重复 zoneId 只收一次）。 */
    public void addZoneConfig(ZoneConfig zoneConfig) {
        Integer zoneId = zoneConfig.getZoneId();
        zoneListLock.lock();
        try {
            if (!zoneIdList.contains(zoneId)) {
                List<ZoneConfig> copy = new ArrayList<ZoneConfig>(zoneConfigList);
                copy.add(zoneConfig);
                zoneIdList.add(zoneId);
                zoneConfigList = copy;
            }
        } finally {
            zoneListLock.unlock();
        }
        zoneConfig.setResourceConfig(this);
    }

    /**
     * 替换该单元下的区服配置列表（加载器每回填一个区服就调一次）。
     *
     * <p><b>包内可见</b>：只有加载器该调它 —— 外部调用会绕过"配置一致才保留对象"的判定，
     * 造成"区服对象和单元配置对不上"。
     */
    void setZoneConfigList(List<ZoneConfig> zoneConfigList) {
        List<ZoneConfig> copy = List.copyOf(zoneConfigList);
        zoneListLock.lock();
        try {
            this.zoneConfigList = copy;
            this.zoneIdList.clear();
            for (ZoneConfig zoneConfig : copy) {
                this.zoneIdList.add(zoneConfig.getZoneId());
            }
        } finally {
            zoneListLock.unlock();
        }
    }

    public int getZoneUnitId() {
        return zoneUnitId;
    }

    /**
     * 本单元归属的节点 id（{@code ZoneUnit.NodeId}）。
     *
     * <p><b>0 的含义</b>：还没回填。归属判断（{@code LocalZoneMatcher#byNodeId}）不会把 0 当成任何节点，
     * 所以这类单元在本机永远不会被加载 —— 宁可「一个区服都没起来」并打出诊断，也不猜一个节点。
     */
    public int getNodeId() {
        return nodeId;
    }

    public List<Integer> getZoneIdList() {
        zoneListLock.lock();
        try {
            return List.copyOf(zoneIdList);
        } finally {
            zoneListLock.unlock();
        }
    }

    public List<ZoneConfig> getZoneConfigList() {
        return zoneConfigList;
    }

    public String getZoneDbName() {
        return zoneDbName;
    }

    public RedisNode getRedisNode(String redisNodeType) {
        String redisNodeName = redisNodeTypeNameMap.get(redisNodeType);
        if (redisNodeName == null) {
            throw new IllegalStateException("<ZoneUnitConfig> 找不到该用途的 Redis 节点：redisNodeType="
                    + redisNodeType + "，已配置的用途=" + redisNodeTypeNameMap.keySet()
                    + "，zoneUnitId=" + zoneUnitId);
        }
        return RedisManager.instance().getRedisNode(redisNodeName);
    }

    public List<ZoneMergeRecord> getZoneMergeRecordList() {
        return zoneMergeRecordList;
    }

    /**
     * 最近一次合服时间；没有记录返回 {@code null}。
     *
     * <p><b>从后往前找</b>（而不是取 max）：合服记录按 {@code RecordDateTime} 升序加载，
     * 倒序遍历拿到第一条命中的就是最新的。
     *
     * @param ignorePredicate 要跳过的记录（例如"不参与活动"的那些）；{@code null} 表示不过滤
     */
    public Date getLatestMergeDateTime(java.util.function.Predicate<ZoneMergeRecord> ignorePredicate) {
        if (zoneMergeRecordList.isEmpty()) {
            return null;
        }
        java.util.function.Predicate<ZoneMergeRecord> predicate =
                ignorePredicate == null ? record -> false : ignorePredicate;
        java.util.ListIterator<ZoneMergeRecord> iterator =
                zoneMergeRecordList.listIterator(zoneMergeRecordList.size());
        while (iterator.hasPrevious()) {
            ZoneMergeRecord record = iterator.previous();
            if (predicate.test(record)) {
                continue;
            }
            return record.recordDateTime == null ? null : new Date(record.recordDateTime.getTime());
        }
        return null;
    }

    /**
     * 该单元下最早的<b>开服日期</b>（精确到天）；没有任何区服时返回 {@code null}。
     *
     * <p>口径照抄外部实现：遍历该单元下的区服配置取最小，<b>不</b>去重、<b>不</b>过滤停用的
     * —— 调用方（统计/活动）要的是"这个单元最早什么时候开的"。
     */
    public Date getMinOpenDate() {
        Date result = null;
        for (ZoneConfig zoneConfig : zoneConfigList) {
            Date openDate = zoneConfig.getOpenDate();
            if (openDate != null && (result == null || result.after(openDate))) {
                result = openDate;
            }
        }
        return result;
    }

    /** 该单元下最早的<b>开服时间</b>（精确到时分秒）；没有任何区服时返回 {@code null}。 */
    public Date getMinOpenDateTime() {
        Date result = null;
        for (ZoneConfig zoneConfig : zoneConfigList) {
            Date openDateTime = zoneConfig.getOpenDateTime();
            if (openDateTime != null && (result == null || result.after(openDateTime))) {
                result = openDateTime;
            }
        }
        return result;
    }

    /** 该单元下最小的开服天数（按给定时间点算）；没有任何区服时返回 0。 */
    public int getMinOpenDays(long timeMs) {
        if (zoneConfigList.isEmpty()) {
            return 0;
        }
        int result = Integer.MAX_VALUE;
        for (ZoneConfig zoneConfig : zoneConfigList) {
            result = Math.min(result, zoneConfig.getOpenDays(timeMs));
        }
        return result;
    }

    /** 该单元下最小的开服天数（按当前时间算）；没有任何区服时返回 0。 */
    public int getMinOpenDays() {
        return getMinOpenDays(System.currentTimeMillis());
    }

    /**
     * 某个玩家是否属于本合服单元。
     *
     * <p><b>口径</b>：玩家 id 的十进制前缀就是原始区号（{@link ZoneUserIdCodec#originZoneIdOf(long)}）；
     * 该区号要么是本单元<b>活着</b>的区服，要么是合服记录里<b>并入本单元的老区</b>。
     * 后者是关键：合服后玩家表 0 迁移，老区玩家仍然在线、仍然属于目标单元。
     *
     * <p><b>非法 id 返回 {@code false} 而不是抛</b>：调用方（登录校验、批量取数）把"不属于"与
     * "不是合法 id"都当作"不能在本单元操作"，两者都不该把一次查询升级成登录异常。
     * 需要区分时用 {@link ZoneUserIdCodec#originZoneIdOf(long)} 自己解。
     */
    public boolean isUserInZone(long userId) {
        int originZoneId;
        try {
            originZoneId = ZoneUserIdCodec.originZoneIdOf(userId);
        } catch (IllegalArgumentException invalidUserId) {
            return false;
        }
        Integer key = Integer.valueOf(originZoneId);
        zoneListLock.lock();
        try {
            return zoneIdList.contains(key) || mergedAwayZoneIdSet.contains(key);
        } finally {
            zoneListLock.unlock();
        }
    }

    /** Redis 节点名列表（诊断用）。 */
    public List<String> getRedisNodeNameList() {
        return redisNodeNameList;
    }

    /**
     * 与另一份单元配置是否<b>结构一致</b>（决定要不要重建单元运行期对象）。
     *
     * <p><b>只比"决定数据落在哪"的字段</b>：单元 id、节点 id、区服库名、Redis 节点名。
     * 这些变了必须重建 —— 否则老对象会继续用旧库/旧节点，表现为"两边数据对不上"。
     *
     * <p><b>不比 {@code zoneIdList}</b>：区服增删由逐服的差异计算处理（新增建、删除销），
     * 单元本身不需要为此重建。早先把它纳入比较，导致"给单元加一个服"会把同单元其它服全部踢下线。
     *
     * <p><b>不比 {@code zoneMergeRecordList}</b>：合服记录是派生信息，真正决定归属的是
     * 区服的 {@code ZoneUnitId} / {@code IsUsing} —— 真实合服改了那两者自然会触发重建；
     * 而"只补一条统计记录"不该踢人。记录变化仍由 {@code ZoneMergeRecordDiff} 打 WARN 并回调
     * {@code onMergeRecordsChanged}，只是不再因此重建。
     */
    public boolean isStructurallyConsistent(ZoneUnitConfig other) {
        if (this == other) {
            return true;
        }
        if (other == null) {
            return false;
        }
        ZoneUnitConfig that = other;
        return zoneUnitId == that.zoneUnitId
                && nodeId == that.nodeId
                && Objects.equals(zoneDbName, that.zoneDbName)
                && redisNodeNameList.equals(that.redisNodeNameList);
    }

    @Override
    public String toString() {
        return "ZoneUnitConfig[zoneUnitId=" + zoneUnitId
                + ", nodeId=" + nodeId
                + ", zoneDbName=" + zoneDbName
                + ", zoneIdList=" + getZoneIdList()
                + ", redisNodeNameList=" + redisNodeNameList + ']';
    }
}
