package com.zyd.game.gameserver.id;

import com.zyd.game.gameserver.db.DbNames;
import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.DbManager;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * <b>发号器的取用入口</b>：按名字拿一个 {@link IdGenerator}，<b>用到才建</b>。
 *
 * <h2>两种发号器</h2>
 * <ul>
 *   <li>{@link #getDbIdGenerator(String)} —— 单段（表 {@code IdGenerator}）：账号 id 这类
 *       「一个名字一段号」的场景；</li>
 *   <li>{@link #getDbWeightedIdGenerator(String)} —— 多段加权（表 {@code IdGeneratorW}）：
 *       用户 id 这类「按区服分段、段有权重」的场景。</li>
 * </ul>
 * 同一个名字只建一次实例 —— 实例里有内存批次，建两份会各自向库划号（浪费号段）。
 *
 * <p><b>并发</b>：{@link ConcurrentHashMap#computeIfAbsent} 保证同名只建一次。
 */
public final class IdGeneratorProvider {

    public static final IdGeneratorProvider instance = new IdGeneratorProvider(
            () -> DbManager.getInstance().getDb(DbNames.RESOURCE));

    private final Supplier<Db> resourceDb;

    private final Map<String, IdGenerator> dbGenerators = new ConcurrentHashMap<String, IdGenerator>();

    private final Map<String, IdGenerator> weightedGenerators = new ConcurrentHashMap<String, IdGenerator>();

    /**
     * @param resourceDb 发号表所在的库（生产传 {@code () -> DbManager...RESOURCE}；
     *                   用例传假实现）。<b>惰性取值</b>：第一次为某个名字建发号器时才取，
     *                   与改造前「首次 get 时才连资源库」的时点一致。
     */
    public IdGeneratorProvider(Supplier<Db> resourceDb) {
        this.resourceDb = Objects.requireNonNull(resourceDb, "resourceDb 不能为 null");
    }

    /** 单段发号器（表 {@code IdGenerator}）。 */
    public IdGenerator getDbIdGenerator(String name) {
        return dbGenerators.computeIfAbsent(name, n -> new DbIdGenerator(n, resourceDb.get()));
    }

    /** 多段加权发号器（表 {@code IdGeneratorW}）。 */
    public IdGenerator getDbWeightedIdGenerator(String name) {
        return weightedGenerators.computeIfAbsent(name, n -> new DbWeightedIdGenerator(n, resourceDb.get()));
    }
}
