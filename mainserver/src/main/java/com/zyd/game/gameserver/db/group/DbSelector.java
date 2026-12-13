package com.zyd.game.gameserver.db.group;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import com.zyd.game.gameserver.db.config.DbGroupSpec;
import com.zyd.game.gameserver.db.config.DbSpec;

/**
 * <b>选库算法</b>：给定一个库组与一个分片键（id），选出库别名。
 *
 * <p><b>定位</b>：退出外部数据库访问层（{@code dbconnector}）的 S3 第一片，对应外部的
 * {@code SingleDbGroup} / {@code IdSingleDbGroup} / {@code IdSegmentHashDbGroup}。
 * 只做「选哪个库」，不建池、不发 SQL —— 所以能对着外部实现做逐 id 对照。
 *
 * <p><b>三种策略（与外部实现逐条一致，抄错的表现是「数据写进了别的库」）</b>：
 * <ul>
 *   <li>{@code SingleDbGroup}：组里只能有 <b>1 个</b>库，任何 id 都选它；</li>
 *   <li>{@code IdSingleDbGroup}：库名 {@code 组名_index}，{@code index = id - 1}；</li>
 *   <li>{@code IdSegmentHashDbGroup}：库名 {@code 组名_index_hash}，
 *       {@code index = id / segmentedStep}、{@code hash = id % segmentedStep % hashDivisor}；
 *       构造时按 {@code availableIdRanges} 过滤掉「不在可用区段里」的库。</li>
 * </ul>
 * 配置键（{@code dbGroup} 作用域）：{@code segmentedStep}（默认 1000000）、
 * {@code hashDivisor}（默认 10）、{@code availableIdRanges}（默认 {@code 0-0}）。
 *
 * <p><b>失败语义（与外部一致，但消息更具体）</b>：
 * <ul>
 *   <li>{@code id <= 0} → {@link IllegalArgumentException}；</li>
 *   <li>id 不在 {@code availableIdRanges} 里 → {@link IllegalArgumentException}；</li>
 *   <li>id 合法但对应库没登记（分段/下标不存在）→ <b>返回 {@code null}</b>
 *       （外部就是这样；调用方必须自己判空 —— 不要在这里改成抛，否则「合法但没开服」会变成启动失败）；</li>
 *   <li>库组实现类不认识 → {@link IllegalStateException}，消息里带类名与已支持的三种。</li>
 * </ul>
 *
 * <p><b>并发</b>：无状态；每次调用按库组现算（库组对象不可变，结果确定）。
 */
public final class DbSelector {

    /** 外部实现的三个类名后缀；本类按后缀分派，S4 时可换成自有类名。 */
    private static final String SINGLE = "SingleDbGroup";
    private static final String ID_SINGLE = "IdSingleDbGroup";
    private static final String ID_SEGMENT_HASH = "IdSegmentHashDbGroup";

    private DbSelector() {
    }

    /**
     * 按分片键选库。
     *
     * @param group      库组（来自 {@code ResourceDbConfigLoader}）
     * @param shardingId 分片键（用户 id / 区服 id 等）
     * @return 库别名；<b>{@code null} 表示该 id 合法但对应库没登记</b>
     */
    public static String select(DbGroupSpec group, long shardingId) {
        String kind = kindOf(group);
        if (SINGLE.equals(kind)) {
            return single(group);
        }
        if (shardingId <= 0) {
            throw new IllegalArgumentException("<DbSelector> 分片键必须为正数：group=" + group.groupName()
                    + " shardingId=" + shardingId);
        }
        if (ID_SINGLE.equals(kind)) {
            return selectIdSingle(group, shardingId);
        }
        return selectSegmentHash(group, shardingId);
    }

    /** 默认库（外部实现是 {@code getDb(1)}；{@code SingleDbGroup} 就是唯一那个）。 */
    public static String selectDefault(DbGroupSpec group) {
        return select(group, 1L);
    }

    /** 组里的全部库别名（{@code SingleDbGroup} 顺序即配置顺序；其余按算法自身的遍历顺序）。 */
    public static List<String> selectAll(DbGroupSpec group) {
        String kind = kindOf(group);
        if (SINGLE.equals(kind)) {
            List<String> one = new ArrayList<String>(1);
            one.add(single(group));
            return one;
        }
        if (ID_SINGLE.equals(kind)) {
            return new ArrayList<String>(idSingleIndex(group).values());
        }
        List<String> all = new ArrayList<String>();
        for (Map<Long, String> byHash : segmentHashMap(group).values()) {
            all.addAll(byHash.values());
        }
        return all;
    }

    /** 名字匹配正则的库（外部 {@code DbGroup#getDbs(String)} 用的是 {@code Pattern.matches}）。 */
    public static List<String> selectMatching(DbGroupSpec group, String regex) {
        Pattern pattern = Pattern.compile(regex);
        List<String> result = new ArrayList<String>();
        for (String name : selectAll(group)) {
            if (pattern.matcher(name).matches()) {
                result.add(name);
            }
        }
        return result;
    }

    /**
     * <b>启动期结构校验</b>：库组的库命名与组参数是否自洽。
     *
     * <p><b>为什么需要</b>：{@link #selectSegmentHash} 的公式是
     * {@code index = id / segmentedStep}、{@code hash = id % segmentedStep % hashDivisor}
     * —— 它<b>假定</b>每个分段下最多有 {@code hashDivisor} 个库（hash 0..divisor-1）。
     * 参数写错时现象不是启动失败，而是<b>运行期某个 id 选不到库</b>：{@link #select} 返回
     * {@code null}，调用方要么 NPE，要么（像日志那样）静默丢数据。那时已经离配置很远了。
     *
     * <p><b>两类结果</b>：
     * <ul>
     *   <li><b>结构性错误 → 抛</b>：库名解析不出 {@code index_hash}、{@code segmentedStep/hashDivisor}
     *       不是正数、同一分段重复登记同一个 hash —— 这些一定不是「还没开服」，而是配置写坏了；</li>
     *   <li><b>覆盖不足 → 返回告警</b>：某分段缺部分 hash、{@code availableIdRanges} 覆盖到没登记的
     *       分段。这些可能是「合法但没开服」（本类的既有契约：{@link #select} 返回 {@code null}，
     *       调用方自己判空），所以不能升级成启动失败；但一定要在启动日志里说清缺什么。</li>
     * </ul>
     *
     * @return 覆盖不足的告警（已带库组名与缺失项）；没有则为空列表
     * @throws IllegalStateException 命名解析失败、参数非正、或同一 hash 重复
     */
    public static List<String> validate(DbGroupSpec group) {
        List<String> warnings = new ArrayList<String>();
        String kind = kindOf(group);
        if (SINGLE.equals(kind)) {
            single(group);
            return warnings;
        }
        if (ID_SINGLE.equals(kind)) {
            idSingleIndex(group);
            return warnings;
        }
        SegmentHashConfig config = segmentHashConfig(group);
        if (config.segmentedStep <= 0) {
            throw new IllegalStateException("<DbSelector> segmentedStep 必须 > 0：group=" + group.groupName()
                    + " 实际=" + config.segmentedStep);
        }
        if (config.hashDivisor <= 0) {
            throw new IllegalStateException("<DbSelector> hashDivisor 必须 > 0：group=" + group.groupName()
                    + " 实际=" + config.hashDivisor);
        }
        Map<Long, java.util.Set<Long>> hashesBySegment = new LinkedHashMap<Long, java.util.Set<Long>>();
        for (DbSpec db : group.dbs()) {
            long[] parsed = parseSegmentHashName(group, db.aliasName());
            if (parsed[0] < 0) {
                throw new IllegalStateException("<DbSelector> 分段下标不能为负：group=" + group.groupName()
                        + " 库=" + db.aliasName());
            }
            java.util.Set<Long> hashes = hashesBySegment.get(parsed[0]);
            if (hashes == null) {
                hashes = new java.util.TreeSet<Long>();
                hashesBySegment.put(parsed[0], hashes);
            }
            if (!hashes.add(parsed[1])) {
                throw new IllegalStateException("<DbSelector> 同一个分段重复登记了同一个 hash：group="
                        + group.groupName() + " 分段=" + parsed[0] + " hash=" + parsed[1]);
            }
        }
        for (Map.Entry<Long, java.util.Set<Long>> entry : hashesBySegment.entrySet()) {
            long segment = entry.getKey();
            java.util.Set<Long> expected = new java.util.TreeSet<Long>();
            for (long h = 0; h < config.hashDivisor; h++) {
                expected.add(h);
            }
            if (!expected.equals(entry.getValue())) {
                java.util.Set<Long> missing = new java.util.TreeSet<Long>(expected);
                missing.removeAll(entry.getValue());
                warnings.add("<DbSelector> 分段缺库：group=" + group.groupName() + " 分段=" + segment
                        + " hashDivisor=" + config.hashDivisor + " 缺 hash=" + missing
                        + "（这些 id 会选不到库，select() 返回 null）。库名必须是「组名_index_hash」");
            }
        }
        collectRangeWarnings(group, config, hashesBySegment.keySet(), warnings);
        return warnings;
    }

    /** {@code availableIdRanges} 覆盖到的分段若没有登记库，记一条告警（那些 id 会选不到库）。 */
    private static void collectRangeWarnings(DbGroupSpec group, SegmentHashConfig config,
                                             java.util.Set<Long> registeredSegments, List<String> warnings) {
        for (long[] range : config.ranges) {
            long low = Math.max(range[0], 1);
            long high = range[1];
            if (low > high) {
                continue;
            }
            long first = low / config.segmentedStep;
            long last = high / config.segmentedStep;
            long expected = last - first + 1;
            long actual = 0;
            for (long segment : registeredSegments) {
                if (segment >= first && segment <= last) {
                    actual++;
                }
            }
            if (actual != expected) {
                warnings.add("<DbSelector> availableIdRanges 覆盖到没有登记库的分段：group="
                        + group.groupName() + " availableIdRanges=" + config.availableIdRanges
                        + " segmentedStep=" + config.segmentedStep + " 需要分段 " + first + ".." + last
                        + "（共 " + expected + " 个）实际已登记=" + registeredSegments
                        + "。要么缩小 availableIdRanges，要么按「组名_index_hash」补齐库");
            }
        }
    }

    // ========== 三种算法 ==========

    private static String single(DbGroupSpec group) {
        List<DbSpec> dbs = group.dbs();
        if (dbs.size() != 1) {
            throw new IllegalStateException("<DbSelector> SingleDbGroup 只能有一个库：group=" + group.groupName()
                    + " 实际=" + dbs.size() + " 个（" + names(group) + "）");
        }
        return dbs.get(0).aliasName();
    }

    private static String selectIdSingle(DbGroupSpec group, long shardingId) {
        return idSingleIndex(group).get(shardingId - 1);
    }

    /** 库名 {@code 组名_index} → {@code index → 别名}。 */
    private static Map<Long, String> idSingleIndex(DbGroupSpec group) {
        Map<Long, String> indexToAlias = new LinkedHashMap<Long, String>();
        for (DbSpec db : group.dbs()) {
            indexToAlias.put(parseIdSingleIndex(group, db.aliasName()), db.aliasName());
        }
        return indexToAlias;
    }

    private static long parseIdSingleIndex(DbGroupSpec group, String aliasName) {
        String postfix = aliasName.substring(group.groupName().length());
        int underscore = postfix.indexOf('_');
        if (underscore < 0 || underscore == postfix.length() - 1) {
            throw new IllegalStateException("<DbSelector> IdSingleDbGroup 的库名必须是「组名_index」：group="
                    + group.groupName() + " 库=" + aliasName);
        }
        return parseLong(postfix.substring(underscore + 1), group, aliasName, "index");
    }

    private static String selectSegmentHash(DbGroupSpec group, long shardingId) {
        SegmentHashConfig config = segmentHashConfig(group);
        if (!config.inAvailableRange(shardingId)) {
            throw new IllegalArgumentException("<DbSelector> 分片键不在可用区段内：group=" + group.groupName()
                    + " shardingId=" + shardingId + " availableIdRanges=" + config.availableIdRanges);
        }
        long segmentedIndex = shardingId / config.segmentedStep;
        long hash = shardingId % config.segmentedStep % config.hashDivisor;
        Map<Long, String> byHash = segmentHashMap(group).get(segmentedIndex);
        return byHash == null ? null : byHash.get(hash);
    }

    /** {@code segmentedIndex → (hash → 别名)}；构造时按 {@code availableIdRanges} 过滤。 */
    private static Map<Long, Map<Long, String>> segmentHashMap(DbGroupSpec group) {
        SegmentHashConfig config = segmentHashConfig(group);
        Map<Long, Map<Long, String>> result = new LinkedHashMap<Long, Map<Long, String>>();
        for (DbSpec db : group.dbs()) {
            long[] parsed = parseSegmentHashName(group, db.aliasName());
            long segmentedIndex = parsed[0];
            long hash = parsed[1];
            long shardingId = segmentedIndex * config.segmentedStep + hash + 1;
            if (!config.inAvailableRange(shardingId)) {
                continue;
            }
            Map<Long, String> byHash = result.get(segmentedIndex);
            if (byHash == null) {
                byHash = new LinkedHashMap<Long, String>();
                result.put(segmentedIndex, byHash);
            }
            byHash.put(hash, db.aliasName());
        }
        return result;
    }

    /** 解析 {@code 组名_index_hash}（按 {@code _} 切分后取最后两段），返回 {@code [index, hash]}。 */
    private static long[] parseSegmentHashName(DbGroupSpec group, String aliasName) {
        String[] parts = aliasName.split("_");
        if (parts.length < 2) {
            throw new IllegalStateException("<DbSelector> IdSegmentHashDbGroup 的库名必须是「组名_index_hash」：group="
                    + group.groupName() + " 库=" + aliasName);
        }
        return new long[]{
                parseLong(parts[parts.length - 2], group, aliasName, "segmentedIndex"),
                parseLong(parts[parts.length - 1], group, aliasName, "hash")};
    }

    // ========== 配置与工具 ==========

    private static SegmentHashConfig segmentHashConfig(DbGroupSpec group) {
        Map<String, String> props = group.otherProperties();
        return new SegmentHashConfig(
                parseLong(props.getOrDefault("segmentedStep", "1000000"), group, null, "segmentedStep"),
                parseLong(props.getOrDefault("hashDivisor", "10"), group, null, "hashDivisor"),
                props.getOrDefault("availableIdRanges", "0-0"));
    }

    private static long parseLong(String raw, DbGroupSpec group, String aliasName, String what) {
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("<DbSelector> " + what + " 不是整数：group=" + group.groupName()
                    + (aliasName == null ? "" : " 库=" + aliasName) + " 值=" + raw, e);
        }
    }

    private static String kindOf(DbGroupSpec group) {
        String className = group.className();
        if (className == null) {
            throw new IllegalStateException("<DbSelector> 库组没有实现类名：group=" + group.groupName());
        }
        if (className.endsWith(ID_SEGMENT_HASH)) {
            return ID_SEGMENT_HASH;
        }
        if (className.endsWith(ID_SINGLE)) {
            return ID_SINGLE;
        }
        if (className.endsWith(SINGLE)) {
            return SINGLE;
        }
        throw new IllegalStateException("<DbSelector> 不认识的库组实现类：" + className + "（group="
                + group.groupName() + "）。当前支持 SingleDbGroup / IdSingleDbGroup / IdSegmentHashDbGroup");
    }

    private static String names(DbGroupSpec group) {
        List<String> names = new ArrayList<String>();
        for (DbSpec db : group.dbs()) {
            names.add(db.aliasName());
        }
        return names.toString();
    }

    /** {@code dbGroup} 作用域里的三个键。 */
    private static final class SegmentHashConfig {

        private final long segmentedStep;
        private final long hashDivisor;
        private final String availableIdRanges;
        private final long[][] ranges;

        private SegmentHashConfig(long segmentedStep, long hashDivisor, String availableIdRanges) {
            this.segmentedStep = segmentedStep;
            this.hashDivisor = hashDivisor;
            this.availableIdRanges = availableIdRanges;
            String[] parts = availableIdRanges.split(",");
            this.ranges = new long[parts.length][];
            for (int i = 0; i < parts.length; i++) {
                String[] bounds = parts[i].split("-");
                long low = Long.parseLong(bounds[0].trim());
                long high = Long.parseLong(bounds[1].trim());
                ranges[i] = new long[]{Math.min(low, high), Math.max(low, high)};
            }
        }

        private boolean inAvailableRange(long id) {
            for (long[] range : ranges) {
                if (id >= range[0] && id <= range[1]) {
                    return true;
                }
            }
            return false;
        }
    }
}
