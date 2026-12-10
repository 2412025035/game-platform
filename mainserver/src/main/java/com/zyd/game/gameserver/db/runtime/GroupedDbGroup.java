package com.zyd.game.gameserver.db.runtime;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

import com.zyd.game.gameserver.db.config.DbGroupSpec;
import com.zyd.game.gameserver.db.group.DbSelector;

/**
 * {@link DbGroup} 的实现：把 {@link DbSelector}（纯算法）与「别名 → {@link Db}」的解析接起来。
 *
 * <p><b>为什么分成两层</b>：选库算法（{@code DbSelector}）必须能与外部实现逐 id 对照，
 * 所以它<b>只认库名</b>、不认连接；本类只做「名字到 {@link Db}」的翻译与参数校验。
 * 这样「选错库」与「连接坏了」是两类不同的失败，排障时不会混。
 *
 * <p><b>为什么持解析函数而不是 Map</b>：连接池是<b>懒建</b>的（见 {@link DbManager}）。
 * 若在构造期把别名解析成 {@link Db}，就等于启动时把所有池都建起来 —— 正是懒建要避免的事。
 * 所以本类只保留「已登记别名集合」与解析函数，真正的 {@link Db} 在第一次 {@link #getDb(long)}
 * 时才由 {@link DbManager} 建出。
 *
 * <p><b>并发</b>：构造后只读（集合与函数都不再变），可安全共享。
 */
final class GroupedDbGroup implements DbGroup {

    private final DbGroupSpec spec;
    private final Set<String> registeredAliases;
    private final Function<String, Db> resolver;

    GroupedDbGroup(DbGroupSpec spec, Set<String> registeredAliases, Function<String, Db> resolver) {
        this.spec = spec;
        this.registeredAliases = registeredAliases;
        this.resolver = resolver;
    }

    @Override
    public String getName() {
        return spec.groupName();
    }

    @Override
    public Db getDb(long shardingId) {
        String alias = DbSelector.select(spec, shardingId);
        return resolve(alias);
    }

    /** 别名已登记才解析；未登记（例如该库没配连接池）返回 {@code null}，与既有语义一致。 */
    private Db resolve(String alias) {
        return alias == null || !registeredAliases.contains(alias) ? null : resolver.apply(alias);
    }

    @Override
    public Db getDb(Object shardingObject) {
        if (shardingObject == null) {
            throw new NullPointerException("<GroupedDbGroup> 分片键不能为 null：group=" + getName());
        }
        if (!(shardingObject instanceof Number)) {
            throw new IllegalArgumentException("<GroupedDbGroup> 分片键必须是数字：group=" + getName()
                    + " 实际类型=" + shardingObject.getClass().getSimpleName());
        }
        return getDb(((Number) shardingObject).longValue());
    }

    @Override
    public Db getDefaultDb() {
        return resolve(DbSelector.selectDefault(spec));
    }

    /**
     * 组里的全部库。
     *
     * <p><b>调用即建池</b>：返回的是真实的 {@link Db}，所以每一条都会触发对应池的懒建。
     * 只想知道「有几个库」时用 {@link #getDbCount()}，不要为了打一行日志把所有池拉起来。
     */
    @Override
    public Collection<Db> getDbs() {
        List<Db> result = new ArrayList<Db>();
        for (String alias : DbSelector.selectAll(spec)) {
            Db db = resolve(alias);
            if (db != null) {
                result.add(db);
            }
        }
        return result;
    }

    @Override
    public Collection<Db> getDbs(String regexName) {
        List<Db> result = new ArrayList<Db>();
        for (String alias : DbSelector.selectMatching(spec, regexName)) {
            Db db = resolve(alias);
            if (db != null) {
                result.add(db);
            }
        }
        return result;
    }

    /** 组里已登记库的个数；<b>不建池</b>（纯计数）。 */
    @Override
    public int getDbCount() {
        int count = 0;
        for (String alias : DbSelector.selectAll(spec)) {
            if (registeredAliases.contains(alias)) {
                count++;
            }
        }
        return count;
    }

    @Override
    public String toString() {
        return "GroupedDbGroup[" + getName() + " dbs=" + registeredAliases + ']';
    }
}
