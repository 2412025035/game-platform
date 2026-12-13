package com.zyd.game.gameserver.db.runtime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.gameserver.db.config.ConnPoolSpec;
import com.zyd.game.gameserver.db.config.DbGroupSpec;
import com.zyd.game.gameserver.db.config.DbSpec;
import com.zyd.game.gameserver.db.group.DbSelector;
import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.jdbc.pool.HikariPools;

/**
 * 进程级<b>数据库入口</b>：登记库组元数据，按库组/分片键<b>懒建连接池</b>并取 {@link Db}。
 *
 * <p><b>定位</b>：退出外部数据库访问层（{@code dbconnector}）的产物，对应外部 {@code DbManager}。
 * 启动链里由 {@code DbConfigInitial} 调 {@link #init}，业务代码通过 {@link #getDbGroup(String)}
 * 取库组、再按分片键取 {@link Db}。
 *
 * <p><b>懒建池（2026-12-02 起）</b>：{@link #init} 只校验并登记元数据，<b>一个连接池都不建</b>；
 * 首次访问某个库（{@link #getDb} / {@link DbGroup#getDb(long)} / {@link #asSqlExecutor}）
 * 才按 {@link ConnPoolSpec} 建池并缓存。理由是云 MySQL 的 {@code max_connections} 是硬配额：
 * 一个进程只承载部分合服单元，却会在启动时把配置里<b>所有</b>逻辑库的池都拉起来（基线 14 个库
 * × {@code minimumIdle=20} = 280 条连接），多进程部署时直接顶满实例上限。
 *
 * <p><b>主从</b>：本工程只连主库。一个库配了<b>多于一个</b>连接池（主 + 从）时<b>启动期失败</b>并指名
 * 库组/库 —— 悄悄只连第一个会让「读从库」变成「读主库」（数据是对的，但压测数字与容量规划全错）。
 * 现有部署每个库只配一个池（实测），所以这条不会触发。
 *
 * <p><b>库名</b>：连接串常常不带库名（基线 URL 以 {@code /?} 结尾），而<b>多个逻辑库共用同一个
 * 物理池</b>。所以库名<b>不能写进池配置</b> —— 那样谁最后建池谁决定库名。库名在
 * {@link JdbcDb} 里按<b>每次借连接</b>下发（{@code setCatalog}）；若 URL 本身已带同一个库名
 * （云代理场景，见 {@link JdbcUrlCatalog}），则不再下发。
 *
 * <p><b>池去重</b>：连接池以 {@link ConnPoolSpec} 的值做键（{@link ConnPoolSpec#equals}）——
 * 同一份池参数只建一个池。这不是优化，是<b>行为对齐</b>：外部 {@code ConnPoolProvider} 按
 * {@code ConnPoolInfo} 去重。
 *
 * <p><b>并发</b>：登记表是<b>不可变快照</b>（{@link #init} 整份替换，读路径不加锁）；
 * 懒建池缓存是 {@link ConcurrentHashMap} 的读快路径 + {@link #lifecycleLock} 下的双重检查，
 * 保证同一个 {@link ConnPoolSpec} 不会被并发建出两个池（那会漏关一个，连接一直挂着）。
 * {@link #init} / {@link #destroy} / {@link #closeUnusedPools} 互斥。
 *
 * <p><b>失败语义</b>：取不到库/库组时抛异常并列出已有的名字（不返回 null —— null 会把报错点推到调用方）。
 * {@link #destroy()} 之后再取库会抛「已销毁」，而不是「没有这个库」。
 */
public final class DbManager {

    private static final DbManager INSTANCE = new DbManager();

    /** 一个逻辑库的登记信息：真实库名 + 建池参数。 */
    private static final class DbEntry {

        private final String catalog;

        private final ConnPoolSpec poolSpec;

        private DbEntry(String catalog, ConnPoolSpec poolSpec) {
            this.catalog = catalog;
            this.poolSpec = poolSpec;
        }
    }

    /** 已登记的逻辑库（别名 → 条目）。{@link #init} 整份替换，读路径无锁。 */
    private volatile Map<String, DbEntry> registeredDbs = Collections.emptyMap();

    /** 已登记的库组（组名 → 库组）。{@link #init} 整份替换，读路径无锁。 */
    private volatile Map<String, DbGroup> groups = Collections.emptyMap();

    /** 已建好的物理池（池参数 → 池）。懒建，{@link #destroy} 清空。 */
    private final ConcurrentHashMap<ConnPoolSpec, PoolEntry> pools =
            new ConcurrentHashMap<ConnPoolSpec, PoolEntry>();

    /** 已下发给调用方的 {@link Db}（库别名 → 库）。懒建；{@link #closeUnusedPools} 可能逐条剔除。 */
    private final ConcurrentHashMap<String, Db> dbs = new ConcurrentHashMap<String, Db>();

    /** 与 {@link #dbs} 同源的 {@link SqlExecutor} 适配器（同一个 {@link Db}，绝不另建池）。 */
    private final ConcurrentHashMap<String, SqlExecutor> executors =
            new ConcurrentHashMap<String, SqlExecutor>();

    /** 互斥生命周期操作（建池 / 销毁 / 卸载），并给懒建池做双重检查。 */
    private final ReentrantLock lifecycleLock = new ReentrantLock();

    /** 实际构造过多少次池（诊断用；见 {@link #getPoolCreateCount()}）。 */
    private int poolCreateCount;

    /** 已销毁：{@link #destroy()} 置位，{@link #init} 复位。 */
    private volatile boolean destroyed;

    /** 建池接缝：生产走 Hikari；用例注入假实现。 */
    private volatile PoolFactory poolFactory = DbManager::createHikariPool;

    /**
     * 进程级单例。
     *
     * <p><b>为什么叫 {@code getInstance} 而不是 {@code instance}</b>：与外部实现同名 ——
     * 业务代码里有 40 余处 {@code DbManager.getInstance()}，切换 import 时一处都不用改。
     */
    public static DbManager getInstance() {
        return INSTANCE;
    }

    /**
     * 登记库组元数据（<b>不建池</b>）。
     *
     * @throws IllegalStateException 已经初始化过、或某个库配了多个连接池（主从）
     */
    public void init(List<DbGroupSpec> specs) {
        lifecycleLock.lock();
        try {
            if (specs == null) {
                throw new IllegalArgumentException("<DbManager> specs 不能为 null");
            }
            if (!registeredDbs.isEmpty()) {
                throw new IllegalStateException("<DbManager> 已经初始化过：库组=" + groups.keySet()
                        + "。重复初始化说明有人绕过了启动链");
            }
            Map<String, DbEntry> newRegisteredDbs = new LinkedHashMap<String, DbEntry>();
            Map<String, DbGroup> newGroups = new LinkedHashMap<String, DbGroup>();
            for (DbGroupSpec group : specs) {
                // 先验选库配置（命名 / hashDivisor / availableIdRanges），再登记库与池参数：
                // 选库算法错的症状是运行期「某个 id 选不到库」，那时已经离配置很远。
                // 覆盖不足只告警（「合法但没开服」是既有契约，见 DbSelector.select 的失败语义）。
                for (String warning : DbSelector.validate(group)) {
                    MainLogger.defaultLog.warn(warning);
                }
                Set<String> registeredAliases = new HashSet<String>();
                for (DbSpec db : group.dbs()) {
                    ConnPoolSpec poolSpec = resolvePoolSpec(group, db);
                    if (poolSpec == null) {
                        continue;
                    }
                    newRegisteredDbs.put(db.aliasName(), new DbEntry(db.realName(), poolSpec));
                    registeredAliases.add(db.aliasName());
                }
                newGroups.put(group.groupName(), new GroupedDbGroup(group,
                        Collections.unmodifiableSet(registeredAliases), this::getDbOrNull));
            }
            registeredDbs = Collections.unmodifiableMap(newRegisteredDbs);
            groups = Collections.unmodifiableMap(newGroups);
            destroyed = false;
            MainLogger.defaultLog.info("<DbManager> 库组已登记（连接池按需懒建）：groups={} dbs={}",
                    groups.keySet(), registeredDbs.keySet());
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * 按库别名取库（首次访问时懒建池）。
     *
     * @throws IllegalStateException 没有这个库（消息里列出已有别名）、或已经销毁
     */
    public Db getDb(String dbName) {
        Db cached = dbName == null ? null : dbs.get(dbName);
        if (cached != null) {
            return cached;
        }
        return materialize(dbName);
    }

    /**
     * 按库组名取库组。
     *
     * @throws IllegalStateException 没有这个库组（消息里列出已有组名）
     */
    public DbGroup getDbGroup(String groupName) {
        DbGroup group = groups.get(groupName);
        if (group == null) {
            throw new IllegalStateException("<DbManager> 没有这个库组：group=" + groupName
                    + " 已登记=" + groups.keySet());
        }
        return group;
    }

    /**
     * 取与库共享同一个连接池的 {@link SqlExecutor}（首次访问时懒建池）。
     *
     * <p><b>为什么必须从这里取而不是 {@code new DbSqlExecutor(getDb(name))}</b>：两者其实等价
     * （{@code getDb} 已缓存），但集中到一处可以保证「永远不会因为适配器而多建一个池」，
     * 也让上层路由（{@code ZoneUserShardRouter}）只依赖一个入口。
     */
    public SqlExecutor asSqlExecutor(String dbName) {
        SqlExecutor cached = dbName == null ? null : executors.get(dbName);
        if (cached != null) {
            return cached;
        }
        lifecycleLock.lock();
        try {
            SqlExecutor existing = dbName == null ? null : executors.get(dbName);
            if (existing != null) {
                return existing;
            }
            Db db = getDb(dbName);
            SqlExecutor created = new DbSqlExecutor(db);
            executors.put(dbName, created);
            return created;
        } finally {
            lifecycleLock.unlock();
        }
    }

    /** 已登记的库别名（诊断用）。 */
    public List<String> getDbNameList() {
        return new ArrayList<String>(registeredDbs.keySet());
    }

    /** 已登记的库组名（诊断用）。 */
    public List<String> getDbGroupNameList() {
        return new ArrayList<String>(groups.keySet());
    }

    /** 已登记的<b>逻辑库</b>数量（诊断用；含尚未访问、因而还没建池的库）。 */
    public int getRegisteredDbCount() {
        return registeredDbs.size();
    }

    /** 实际被访问过、因而已建出 {@link Db} 的逻辑库数量（诊断用）。 */
    public int getActiveDbCount() {
        return dbs.size();
    }

    /**
     * 已建的<b>物理连接池</b>数量（诊断用）。
     *
     * <p>基线上它应当<b>远小于</b>逻辑库数量：14 个逻辑库指向同一个物理库，所以只有 1 个池。
     * 若这个数等于逻辑库数量，说明池去重失效了 —— 表现是启动期连接数暴涨（见类注释）。
     */
    public int getPoolCount() {
        return pools.size();
    }

    /**
     * 实际构造过多少个连接池（诊断用）。
     *
     * <p><b>为什么与 {@link #getPoolCount()} 分开</b>：两者在正确实现里应当相等。
     * 若前者大于后者，说明「按池参数去重」失效了 —— 每个逻辑库都新建了一个池，
     * 后建的在 Map 里覆盖了先建的，<b>而先建的那个没有关</b>（连接一直挂着）。
     * 这个差值就是判据；只看 Map 大小会得到「只有 1 个池」的假象。
     */
    public int getPoolCreateCount() {
        return poolCreateCount;
    }

    /**
     * 关闭<b>未被任何活跃库引用</b>的连接池（云 RDS 连接数回收）。
     *
     * <p><b>用法</b>：热迁移把某些合服单元/区服迁走之后，进程不再承载它们，
     * 传「本进程仍在用的库别名」进来即可释放对应的云实例连接配额。
     *
     * <p><b>为什么还要剔除 {@link Db} 缓存</b>：池关了以后，缓存的 {@link JdbcDb} 每次借连接都会
     * 失败。必须把它们一起剔除，之后 {@link #getDb} 才会重新懒建池 —— 否则「迁走又迁回」的单元
     * 会拿到一个永久坏的库对象，而错误只在第一次发 SQL 时才出现。
     *
     * <p><b>安全边界</b>：只会关「不在 {@code activeDbNames} 里的库」所用的池。调用方若漏传仍在用的
     * 库，那个库会被关掉 —— 本方法<b>无法</b>知道业务侧是否还持有 {@link Db} 引用，
     * 所以传参必须来自「本进程当前承载的单元」这一权威集合。
     *
     * @param activeDbNames 仍在使用的库别名（{@code null} 视为空集合，会关掉全部已建池）
     * @return 被关闭的池数量
     */
    public int closeUnusedPools(Set<String> activeDbNames) {
        lifecycleLock.lock();
        try {
            Set<ConnPoolSpec> inUse = new HashSet<ConnPoolSpec>();
            if (activeDbNames != null) {
                for (String name : activeDbNames) {
                    DbEntry entry = registeredDbs.get(name);
                    if (entry != null && entry.poolSpec != null) {
                        inUse.add(entry.poolSpec);
                    }
                }
            }
            Set<ConnPoolSpec> closedSpecs = new HashSet<ConnPoolSpec>();
            int closed = 0;
            Iterator<Map.Entry<ConnPoolSpec, PoolEntry>> iterator = pools.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<ConnPoolSpec, PoolEntry> entry = iterator.next();
                if (inUse.contains(entry.getKey())) {
                    continue;
                }
                closePool(entry.getValue());
                iterator.remove();
                closedSpecs.add(entry.getKey());
                closed++;
            }
            if (!closedSpecs.isEmpty()) {
                // 用同一个池的库一起失效，否则它们会拿着已关闭的池继续借连接
                dbs.entrySet().removeIf(cached -> usesClosedPool(cached.getKey(), closedSpecs));
                executors.entrySet().removeIf(cached -> usesClosedPool(cached.getKey(), closedSpecs));
            }
            return closed;
        } finally {
            lifecycleLock.unlock();
        }
    }

    /** 关闭全部连接池并清空登记表。<b>幂等</b>。 */
    public void destroy() {
        lifecycleLock.lock();
        try {
            for (PoolEntry pool : pools.values()) {
                closePool(pool);
            }
            pools.clear();
            poolCreateCount = 0;
            dbs.clear();
            executors.clear();
            registeredDbs = Collections.emptyMap();
            groups = Collections.emptyMap();
            destroyed = true;
        } finally {
            lifecycleLock.unlock();
        }
    }

    // ========== 内部 ==========

    /**
     * 懒建池并构造 {@link Db}（慢路径，只在生命周期锁内跑）。
     *
     * <p>锁内必须<b>再查一次</b>缓存：并发首次访问时，先拿到锁的线程已经建好了，后进来的要直接返回，
     * 否则同一个 {@link ConnPoolSpec} 会被建两次（后者覆盖前者，前者漏关）。
     */
    private Db materialize(String dbName) {
        lifecycleLock.lock();
        try {
            Db cached = dbName == null ? null : dbs.get(dbName);
            if (cached != null) {
                return cached;
            }
            if (destroyed) {
                throw new IllegalStateException("<DbManager> 已经销毁，不能再取库：name=" + dbName
                        + "。销毁之后取库说明有代码在关服流程之后还在发 SQL");
            }
            DbEntry entry = dbName == null ? null : registeredDbs.get(dbName);
            if (entry == null) {
                throw new IllegalStateException("<DbManager> 没有这个库：name=" + dbName + " 已登记="
                        + registeredDbs.keySet() + "。检查资源库 LogicDbSource 与 availableDbGroups");
            }
            PoolEntry pool = obtainPool(entry.poolSpec, dbName);
            JdbcDb db = new JdbcDb(dbName, catalogFor(entry, entry.poolSpec), pool.dataSource());
            dbs.put(dbName, db);
            return db;
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * 本逻辑库要不要下发 {@code setCatalog}。
     *
     * <p>URL 已经显式写了同一个库名时返回 {@code null}（不下发）：这是云数据库代理的推荐形态
     * （见 {@link JdbcUrlCatalog}）。比较用<b>精确相等</b>，不做忽略大小写 —— MySQL 在 Linux 上
     * 库名区分大小写，{@code User} 与 {@code user} 是两个库，跳过 {@code setCatalog} 会打错库。
     */
    private static String catalogFor(DbEntry entry, ConnPoolSpec poolSpec) {
        String catalog = entry.catalog;
        if (catalog == null || catalog.isEmpty()) {
            return catalog;
        }
        String urlDatabase = JdbcUrlCatalog.databaseOf(poolSpec.url()).orElse(null);
        if (catalog.equals(urlDatabase)) {
            return null;
        }
        return catalog;
    }

    private PoolEntry obtainPool(ConnPoolSpec spec, String poolNameHint) {
        PoolEntry existing = pools.get(spec);
        if (existing != null) {
            return existing;
        }
        PoolEntry created = poolFactory.create(spec, poolNameHint);
        if (created == null) {
            throw new IllegalStateException("<DbManager> 建池接缝返回了 null：db=" + poolNameHint
                    + " spec=" + spec);
        }
        pools.put(spec, created);
        poolCreateCount++;
        return created;
    }

    private void closePool(PoolEntry pool) {
        try {
            pool.close();
        } catch (RuntimeException e) {
            // 关服/卸载路径：一个池关失败不能挡住其它池，但必须留下线索
            MainLogger.defaultLog.warn("<DbManager> 关闭连接池失败", e);
        }
    }

    private boolean usesClosedPool(String dbName, Set<ConnPoolSpec> closedSpecs) {
        DbEntry entry = registeredDbs.get(dbName);
        return entry != null && closedSpecs.contains(entry.poolSpec);
    }

    /** 库组解析用：已登记则懒建并返回，否则 {@code null}（{@link DbGroup} 的既有语义）。 */
    private Db getDbOrNull(String dbName) {
        return registeredDbs.containsKey(dbName) ? getDb(dbName) : null;
    }

    private static PoolEntry createHikariPool(ConnPoolSpec pool, String poolNameHint) {
        // 池级配置里不放 catalog：库名按逻辑库在 JdbcDb.borrow() 里下发（见类注释「库名」）
        HikariDataSource dataSource = HikariPools.create(pool.url(), pool.user(), pool.password(),
                pool.driver(), new LinkedHashMap<String, String>(pool.properties()), poolNameHint);
        return new PoolEntry(dataSource, dataSource);
    }

    /**
     * 校验一个库的连接池配置并返回唯一的那个池参数。
     *
     * @return {@code null} 表示这个库没有可用连接池（已跳过并记 WARN）
     */
    private static ConnPoolSpec resolvePoolSpec(DbGroupSpec group, DbSpec db) {
        List<ConnPoolSpec> connPools = db.connPools();
        if (connPools.isEmpty()) {
            MainLogger.defaultLog.warn("<DbManager> 库没有可用的连接池，跳过：group={} db={}",
                    group.groupName(), db.aliasName());
            return null;
        }
        if (connPools.size() > 1) {
            throw new IllegalStateException("<DbManager> 暂不支持主从多连接池：group=" + group.groupName()
                    + " db=" + db.aliasName() + " 池数=" + connPools.size()
                    + "。悄悄只连第一个会让「读从库」变成「读主库」—— 先改配置，或把主从读做出来");
        }
        return connPools.get(0);
    }

    // ========== 用例接缝（包内可见） ==========

    /** 仅用于用例：建一个独立实例，避免污染进程单例。 */
    DbManager() {
    }

    /** 仅用于用例：替换建池接缝（生产不需要改）。 */
    void setPoolFactory(PoolFactory poolFactory) {
        this.poolFactory = poolFactory;
    }
}
