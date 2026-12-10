package com.zyd.game.gameserver.config.tables;

import com.zyd.game.config.runtime.LoadedTable;

import java.util.List;

/**
 * <b>一张表的只读快照</b>（通用）：装载 / 卸载 / 按主键查。
 *
 * <h2>为什么每张表一个 holder，而不是一个大 Map</h2>
 * 大 Map 的键是字符串，调用方写 {@code map.get("stuff")} 时既不知道返回什么类型，
 * 也无法在编译期发现「把 stuff 当 currency 用」。每张表一个 {@code TableHolder<T>}
 * 由它的 Catalog 持有，类型在调用点就是确定的；而「有哪些表」这个清单由各领域的
 * {@link ConfigTableProvider} 声明，只被 {@link ConfigTablesInitial} 收集一次。
 *
 * <h2>并发</h2>
 * {@link #table} 是 {@code volatile} 指向<b>不可变</b>的 {@link LoadedTable}，读路径无锁；
 * 装载发生在启动期与热更入口（单线程），销毁在关闭链里。
 *
 * <h2>没装载时为什么抛而不是返回 null / 空表</h2>
 * 没装载意味着装配出错（没配 {@code com.zyd.game.configDir}，或启动链漏了这一步）。
 * 返回 {@code null} 会让调用方把它当成「这个 id 不存在」——「货币查不到」被静默处理，
 * 与「配置没加载」是两回事，混在一起会查很久。要分支请先问 {@link #isLoaded()}。
 */
public final class TableHolder<T> {

    private final String tableName;

    private volatile LoadedTable<T> table;

    public TableHolder(String tableName) {
        this.tableName = tableName;
    }

    /**
     * 装载。
     *
     * @throws IllegalArgumentException {@code loaded} 为 {@code null}
     * @throws IllegalStateException    已经装载过（重复装载说明调用方漏了 {@link #clear()}）
     */
    public void install(LoadedTable<T> loaded) {
        if (loaded == null) {
            throw new IllegalArgumentException("装载的表不能为 null：" + tableName);
        }
        if (table != null) {
            throw new IllegalStateException("表「" + tableName + "」已经装载过（" + table.size()
                    + " 行），不允许重复装载：两份数据谁生效取决于调用顺序");
        }
        table = loaded;
    }

    /** 卸载（关闭链或热更换快照前调用）。之后 {@link #get} / {@link #all} 会抛。 */
    public void clear() {
        table = null;
    }

    /**
     * 原子替换（热更）。
     *
     * <p><b>为什么不是 {@code clear()} + {@code install()}</b>：那样会存在一个窗口，
     * 期间读方看到「未装载」并抛 {@code IllegalStateException} —— 热更时玩家正好在查物品，
     * 就会收到一条「配置没加载」的错误。这里用一次 {@code volatile} 写完成替换，
     * 读方要么看到旧快照、要么看到新快照，永远看不到空。
     *
     * <p><b>边界</b>：单张表内是原子的；多张表之间（currency 与 stuff）是两次写，
     * 存在极短的「一新一旧」窗口。配置校验在替换之前已经全部通过，且单次查询只读一张表，
     * 所以这个窗口不影响正确性 —— 真要跨表原子，需要把整份快照放一个 holder 里。
     *
     * @throws IllegalArgumentException {@code loaded} 为 {@code null}
     */
    public void replace(LoadedTable<T> loaded) {
        if (loaded == null) {
            throw new IllegalArgumentException("替换的表不能为 null：" + tableName);
        }
        table = loaded;
    }

    public boolean isLoaded() {
        return table != null;
    }

    public int size() {
        return require().size();
    }

    /** 按主键查；不存在返回 {@code null}（业务上的「没有这个 id」）。 */
    public T get(String key) {
        return require().get(key);
    }

    /** 全部行（产物里的顺序，即主键升序）。 */
    public List<T> all() {
        return require().rows();
    }

    private LoadedTable<T> require() {
        LoadedTable<T> current = table;
        if (current == null) {
            throw new IllegalStateException("配置表「" + tableName + "」还没有装载：启动链里 "
                    + ConfigTablesInitial.class.getSimpleName() + " 没跑，或 "
                    + ConfigTablesInitial.CONFIG_DIR_PROPERTY + " 没有配置");
        }
        return current;
    }
}
