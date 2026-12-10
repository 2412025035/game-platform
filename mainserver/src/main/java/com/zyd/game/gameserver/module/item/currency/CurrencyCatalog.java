package com.zyd.game.gameserver.module.item.currency;

import com.zyd.game.config.runtime.LoadedTable;
import com.zyd.game.gameserver.config.tables.TableHolder;
import com.zyd.game.gameserver.module.item.ItemConfigTables;

import java.util.List;

/**
 * <b>已加载的货币表</b>：进程内唯一的只读快照，启动期装载一次。
 *
 * <h2>为什么是静态持有而不是注入</h2>
 * 与 {@code ConfigCaches} 同样的判断：读配置的地方散在业务各处（掉落、商店、GM 列表），
 * 让每个调用方都接一条注入链，最后会变成「有人注入了、有人自己 new 了一份」——
 * 两份数据的差异只会在某个玩法上表现成「数值对不上」。这里只允许
 * {@link #install} 一个入口，且它只被启动链调用。
 *
 * <h2>并发与失败语义</h2>
 * 见 {@link TableHolder}：读路径无锁；没装载时 {@link #get} / {@link #all} <b>抛</b>而不是
 * 返回 {@code null} / 空表 —— 要分支请先问 {@link #isLoaded()}。
 */
public final class CurrencyCatalog {

    private static final TableHolder<CurrencyConfig> HOLDER = new TableHolder<>(ItemConfigTables.CURRENCY);

    private CurrencyCatalog() {
    }

    /** 装载（启动链调用一次）。 */
    public static void install(LoadedTable<CurrencyConfig> loaded) {
        HOLDER.install(loaded);
    }

    /** 原子替换（热更），读方不会看到「未装载」的中间态。 */
    public static void replace(LoadedTable<CurrencyConfig> loaded) {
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
     * @param id 货币 id
     * @return 定义；id 不存在返回 {@code null}（业务上的「没有这个货币」）
     * @throws IllegalStateException 配置还没装载
     */
    public static CurrencyConfig get(long id) {
        return HOLDER.get(Long.toString(id));
    }

    /**
     * 全部定义（按产物里的顺序，即主键升序）。
     *
     * @throws IllegalStateException 配置还没装载
     */
    public static List<CurrencyConfig> all() {
        return HOLDER.all();
    }
}
