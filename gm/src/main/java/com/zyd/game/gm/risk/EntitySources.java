package com.zyd.game.gm.risk;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>多个实体来源的组合</b>：按顺序问每个来源，去重后交出本轮实体。
 *
 * <h2>语义</h2>
 * <ul>
 *   <li><b>去重</b>：同一个 {@code 类型:id} 只留一次（先出现的保留，顺序稳定）；</li>
 *   <li><b>有界</b>：总数有上限，满了就截断 —— 一轮的读取量必须有上限，
 *       否则某个来源突然变多会把一轮拖成长事务；</li>
 *   <li><b>单个失败不影响其他</b>：某个来源抛异常时跳过它并计数，其余照常；</li>
 *   <li>任何来源返回 {@code null} 或畸形条目都跳过。</li>
 * </ul>
 *
 * <p><b>并发</b>：不可变；来源本身由实现保证线程安全。
 */
public final class EntitySources implements EntitySource {

    /** 一轮默认上限：与最近实体索引的容量同量级，足够覆盖 20 秒一轮的活跃实体。 */
    public static final int DEFAULT_LIMIT = 50_000;

    private final List<EntitySource> sources;

    private final int limit;

    private EntitySources(List<EntitySource> sources, int limit) {
        this.sources = List.copyOf(sources);
        this.limit = limit;
    }

    public static EntitySources of(int limit, EntitySource... sources) {
        List<EntitySource> list = new ArrayList<>();
        if (sources != null) {
            for (EntitySource source : sources) {
                if (source != null) {
                    list.add(source);
                }
            }
        }
        return new EntitySources(list, limit <= 0 ? DEFAULT_LIMIT : limit);
    }

    public static EntitySources of(EntitySource... sources) {
        return of(DEFAULT_LIMIT, sources);
    }

    /** 来源名（诊断用）。 */
    public List<String> sourceNames() {
        return sources.stream().map(EntitySource::name).toList();
    }

    @Override
    public String name() {
        return "composite";
    }

    @Override
    public List<String[]> entities() {
        if (sources.isEmpty()) {
            return List.of();
        }
        Map<String, String[]> merged = new LinkedHashMap<>();
        for (EntitySource source : sources) {
            List<String[]> batch;
            try {
                batch = source.entities();
            } catch (RuntimeException e) {
                // 单个来源坏掉不影响其他来源：决策面是附加能力。
                org.slf4j.LoggerFactory.getLogger(EntitySources.class)
                        .warn("<RiskEntitySources> 来源 {} 失败，已跳过：{}", source.name(), e.getMessage());
                continue;
            }
            if (batch == null) {
                continue;
            }
            for (String[] pair : batch) {
                if (pair == null || pair.length < 2 || pair[0] == null || pair[1] == null) {
                    continue;
                }
                if (merged.size() >= limit) {
                    return new ArrayList<>(merged.values());
                }
                merged.putIfAbsent(pair[0] + ':' + pair[1], new String[] { pair[0], pair[1] });
            }
        }
        return new ArrayList<>(merged.values());
    }
}
