package com.zyd.game.gameserver.zone.config;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * <b>玩家资产库路由的唯一真源</b>：{@code 原始区号 -> userDbAlias}。
 *
 * <p><b>为什么要有它</b>：老架构里「某个玩家落哪个库」有两套说法 —— 单人读写按
 * {@code UserIdRanges} 算，全服扫库按 {@code UserDbRegexNames} 正则去猜。两套之间一旦漂移，
 * 表现是「读 A 库、写 B 库」，余额像凭空变化，而两边日志都正常。本类把两件事收成一份映射：
 * <b>单元全库列表 = 该单元下属区号逐个查同一张表再取并集</b>，不再有第二套算法。
 *
 * <p><b>覆盖范围必须含「已合服的老区」</b>：合服后玩家表 0 迁移 —— 7 服玩家永远落
 * {@code user_z7}。老区（{@code IsUsing=0}）虽然不再作为入口加载，但它的玩家仍然在线，
 * 它的 {@code originZoneId} 仍必须能查到 {@code user_z7}。所以本表的键集合 = 活着的区号
 * 加上合服记录里出现过的全部老区号。
 *
 * <p><b>默认命名</b>：没显式配别名时按 {@code user_z<originZoneId>} 推导；显式配置优先
 * （支持「几个小服合成一个大库」或「大服单独一个库」这类部署）。
 *
 * <p><b>不可变</b>：构造后只读，随 {@link ZoneTopologySnapshot} 整份替换 —— 热更时读方要么看到
 * 旧表、要么看到新表，不会「一半老一半新」。
 *
 * <p><b>并发</b>：不可变，可被任意线程共享；查询无锁。
 */
public final class UserDbRouteTable {

    private static final UserDbRouteTable EMPTY = new UserDbRouteTable(
            Collections.<Integer, String>emptyMap(), Collections.<Integer, List<String>>emptyMap());

    /** 原始区号 → 玩家资产库别名（含已合服老区）。 */
    private final Map<Integer, String> zoneIdToUserDbAlias;

    /** 合服单元 id → 该单元管辖的全部玩家库别名（去重、升序）。 */
    private final Map<Integer, List<String>> unitIdToUserDbAliases;

    private UserDbRouteTable(Map<Integer, String> zoneIdToUserDbAlias,
                             Map<Integer, List<String>> unitIdToUserDbAliases) {
        this.zoneIdToUserDbAlias = zoneIdToUserDbAlias;
        this.unitIdToUserDbAliases = unitIdToUserDbAliases;
    }

    /** 空表（尚未成功加载过拓扑时使用）。 */
    public static UserDbRouteTable empty() {
        return EMPTY;
    }

    /**
     * 建表。
     *
     * @param explicitOverrides      显式别名（区号 → 库别名）；{@code null} / 空表示全按默认命名
     * @param allZoneIds             需要能被反解的全部区号（<b>含已合服老区</b>）
     * @param unitToOriginZoneIds    合服单元 → 它管辖的原始区号（活着的 + 已并入的老区）
     * @throws IllegalArgumentException 区号非正、或显式别名是空白
     */
    public static UserDbRouteTable of(Map<Integer, String> explicitOverrides,
                                      Collection<Integer> allZoneIds,
                                      Map<Integer, Set<Integer>> unitToOriginZoneIds) {
        Map<Integer, String> overrides = explicitOverrides == null
                ? Collections.<Integer, String>emptyMap() : explicitOverrides;
        TreeSet<Integer> zoneIds = new TreeSet<Integer>();
        if (allZoneIds != null) {
            for (Integer zoneId : allZoneIds) {
                if (zoneId != null) {
                    zoneIds.add(zoneId);
                }
            }
        }
        if (unitToOriginZoneIds != null) {
            // 单元列表里出现、但没进 allZoneIds 的区号也一并纳入：
            // 否则「单元全库列表」里会有一个查不到别名的区号（两套说法又出现了）
            for (Set<Integer> unitZoneIds : unitToOriginZoneIds.values()) {
                if (unitZoneIds == null) {
                    continue;
                }
                for (Integer zoneId : unitZoneIds) {
                    if (zoneId != null) {
                        zoneIds.add(zoneId);
                    }
                }
            }
        }
        Map<Integer, String> zoneToAlias = new TreeMap<Integer, String>();
        for (Integer zoneId : zoneIds) {
            if (zoneId.intValue() < 1) {
                throw new IllegalArgumentException("<UserDbRouteTable> 区号必须为正：zoneId=" + zoneId);
            }
            String alias = overrides.get(zoneId);
            if (alias == null) {
                alias = defaultAlias(zoneId.intValue());
            } else if (alias.trim().isEmpty()) {
                throw new IllegalArgumentException("<UserDbRouteTable> 显式库别名不能为空白：zoneId=" + zoneId);
            } else {
                alias = alias.trim();
            }
            zoneToAlias.put(zoneId, alias);
        }
        Map<Integer, List<String>> unitToAliases = new TreeMap<Integer, List<String>>();
        if (unitToOriginZoneIds != null) {
            for (Map.Entry<Integer, Set<Integer>> entry : unitToOriginZoneIds.entrySet()) {
                if (entry.getKey() == null) {
                    continue;
                }
                TreeSet<String> aliases = new TreeSet<String>();
                if (entry.getValue() != null) {
                    for (Integer zoneId : entry.getValue()) {
                        if (zoneId == null) {
                            continue;
                        }
                        // zoneToAlias 已保证包含它（上面做了并集），这里不会取到 null
                        aliases.add(zoneToAlias.get(zoneId));
                    }
                }
                unitToAliases.put(entry.getKey(), Collections.unmodifiableList(
                        new java.util.ArrayList<String>(aliases)));
            }
        }
        return new UserDbRouteTable(Collections.unmodifiableMap(zoneToAlias),
                Collections.unmodifiableMap(unitToAliases));
    }

    /** 默认命名约定：{@code user_z<originZoneId>}。 */
    public static String defaultAlias(int originZoneId) {
        return "user_z" + originZoneId;
    }

    /** 原始区号对应的玩家库别名；该区号未登记时为空。 */
    public Optional<String> userDbAliasOfZone(int originZoneId) {
        return Optional.ofNullable(zoneIdToUserDbAlias.get(Integer.valueOf(originZoneId)));
    }

    /**
     * 玩家 id 对应的玩家库别名。
     *
     * @throws IllegalArgumentException 玩家 id 不是合法的十进制区号编码（见 {@link ZoneUserIdCodec}）
     */
    public Optional<String> userDbAliasOfUser(long userId) {
        return userDbAliasOfZone(ZoneUserIdCodec.originZoneIdOf(userId));
    }

    /**
     * 全部玩家库别名（去重、升序）。
     *
     * <p><b>与单人路由同源</b>：直接来自 {@link #userDbAliasOfZone(int)} 的同一张映射，
     * 所以「全量扫描」不可能扫到单人读写不会用的库，也不会漏掉任何一个。
     * 需要按单元细分时用 {@link #userDbAliasesOfUnit(int)}。
     *
     * @return 不可变列表；路由表为空时返回空列表
     */
    public List<String> allUserDbAliases() {
        return Collections.unmodifiableList(new ArrayList<String>(new TreeSet<String>(zoneIdToUserDbAlias.values())));
    }

    /**
     * 某合服单元管辖的全部玩家库别名（去重、升序）。
     *
     * <p><b>与单人路由 100% 同源</b>：列表里的每一项都来自 {@link #userDbAliasOfZone(int)} 的同一个映射，
     * 所以「全服扫库」不可能扫到单人读写不会用的库，也不会漏掉任何一个。
     *
     * @return 不可变列表；单元未登记时返回空列表
     */
    public List<String> userDbAliasesOfUnit(int unitId) {
        List<String> aliases = unitIdToUserDbAliases.get(Integer.valueOf(unitId));
        return aliases == null ? Collections.<String>emptyList() : aliases;
    }

    /** 已登记区号数量（含已合服老区，诊断用）。 */
    public int zoneCount() {
        return zoneIdToUserDbAlias.size();
    }

    /** 已登记单元数量（诊断用）。 */
    public int unitCount() {
        return unitIdToUserDbAliases.size();
    }

    @Override
    public String toString() {
        return "UserDbRouteTable[zones=" + zoneIdToUserDbAlias.size()
                + ", units=" + unitIdToUserDbAliases + ']';
    }
}
