package com.zyd.game.gameserver.module.item.stuff;

import com.zyd.game.config.runtime.LoadedTable;
import com.zyd.game.gameserver.config.tables.TableHolder;
import com.zyd.game.gameserver.module.item.ItemConfigTables;

import java.util.List;

/**
 * <b>已加载的材料表</b>：进程内唯一的只读快照，启动期装载一次。
 *
 * <p>形状与理由与 {@link com.zyd.game.gameserver.module.item.currency.CurrencyCatalog} 完全一致
 * （静态持有、装载一次、没装载时抛）—— 这里不再重复解释，见那一份的类注释。
 */
public final class StuffCatalog {

    private static final TableHolder<StuffConfig> HOLDER = new TableHolder<>(ItemConfigTables.STUFF);

    private StuffCatalog() {
    }

    /** 装载（启动链调用一次）。 */
    public static void install(LoadedTable<StuffConfig> loaded) {
        HOLDER.install(loaded);
    }

    /** 原子替换（热更），读方不会看到「未装载」的中间态。 */
    public static void replace(LoadedTable<StuffConfig> loaded) {
        HOLDER.replace(loaded);
    }

    /** 卸载（关闭链调用）。 */
    public static void clear() {
        HOLDER.clear();
    }

    /** 是否已装载。 */
    public static boolean isLoaded() {
        return HOLDER.isLoaded();
    }

    /** 行数。 */
    public static int size() {
        return HOLDER.size();
    }

    /**
     * 按 id 查。
     *
     * @param id 材料 id
     * @return 定义；id 不存在返回 {@code null}（业务上的「没有这个材料」）
     * @throws IllegalStateException 配置还没装载
     */
    public static StuffConfig get(long id) {
        return HOLDER.get(Long.toString(id));
    }

    /**
     * 全部定义（按产物里的顺序，即主键升序）。
     *
     * @throws IllegalStateException 配置还没装载
     */
    public static List<StuffConfig> all() {
        return HOLDER.all();
    }
}
