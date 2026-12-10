package com.zyd.game.gameserver.module.item;

import com.zyd.game.config.problem.ConfigProblem;
import com.zyd.game.misc.item.ItemType;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>同一物品类型下，各来源表的定义 id 不能重叠</b>（物品模块的业务规则）。
 *
 * <p>为什么这条必须成立：{@link JsonlItemCatalog#define} 按 {@code SOURCES} 的顺序
 * 取<b>第一个命中</b>的定义。两张表有同一个 id 时，后一张的定义永远查不到 ——
 * 表现是「某批物品的上限/启停按另一张表算」，而两边的数据看起来都正常。
 *
 * <p>今天只有 currency（CURRENCY）与 stuff（PROP），类型不同所以恒真；
 * 它守的是同一类型多来源的那一天（{@code prop} / {@code piece} 迁入后）。
 *
 * <p><b>定位</b>：物品模块的领域规则，由 {@link ItemConfigTables#validate} 调用。
 * 它不在公共配置包里，因为「哪些表提供同一种物品」只有物品模块知道。
 *
 * <p><b>并发</b>：无状态，只在启动链与热更入口（单线程）调用。
 */
public final class ItemIdOverlapRule {

    private ItemIdOverlapRule() {
    }

    /**
     * 按「产物名 → 该表全部定义 id」检查重叠。
     *
     * @param idsByTable 产物名（与 {@link JsonlItemCatalog.Source#tableName()} 一致）→ 该表的定义 id
     * @param sources    来源声明（决定哪个产物属于哪种 {@link ItemType}）
     * @return 问题列表
     */
    public static List<ConfigProblem> checkIdsByTable(Map<String, List<Long>> idsByTable,
                                                      List<JsonlItemCatalog.Source> sources) {
        Map<ItemType, Map<Long, String>> seen = new EnumMap<>(ItemType.class);
        List<ConfigProblem> problems = new ArrayList<>();
        for (JsonlItemCatalog.Source source : sources) {
            List<Long> ids = idsByTable.get(source.tableName());
            if (ids == null) {
                throw new IllegalStateException("<ItemIdOverlapRule> 没有「" + source.tableName()
                        + "」的 id 列表（已提供：" + idsByTable.keySet() + "）："
                        + "新增表时要在 ItemConfigTables.validate 里同步登记");
            }
            Map<Long, String> seenIds = seen.computeIfAbsent(source.type(), type -> new HashMap<>());
            for (Long id : ids) {
                String previous = seenIds.putIfAbsent(id, source.tableName());
                if (previous != null) {
                    problems.add(new ConfigProblem(source.tableName(), source.tableName(), 0, "编号",
                            Long.toString(id),
                            "类型「" + source.type().storageName() + "」下 id " + id
                                    + " 与表「" + previous + "」重复：同一类型由多张表提供定义时，"
                                    + "id 段必须不重叠（查定义按来源顺序取第一个命中的，"
                                    + "后一张表的这一行永远查不到）"));
                }
            }
        }
        return problems;
    }
}
