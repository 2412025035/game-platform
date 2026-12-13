package com.zyd.game.gameserver.config;

import com.zyd.game.gameserver.db.DbNames;
import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.misc.consts.CommonConfigKeys;

/**
 * <b>心跳 / 区服状态库的解析</b>：{@code enableMemoryDb=true} 用内存库组，否则用资源库组。
 *
 * <p><b>为什么需要这个类</b>：原先这两处（{@code ZoneManager} 的区服心跳与
 * {@code ZonePlatformState} 写入、{@code RMIProvider} 的心跳服务）都调一个外部工具类。
 * 那条依赖退出后它要一起删，于是把
 * 「读哪个配置键、落到哪个库组」这两条事实搬到本模块。
 *
 * <p><b>与外部实现的一致性</b>（改之前先读）：
 * <ul>
 *   <li>键名 {@code enableMemoryDb}、缺省 {@code false}、{@code true → MEMORY / false → RESOURCE}
 *       与外部实现逐项相同（见 {@code CommonConfigKeys.ENABLE_MEMORY_DB_KEY}）；</li>
 *   <li>外部实现在<b>类初始化</b>时求值一次并缓存；这里改为<b>首次调用</b>时求值并缓存，
 *       避免「静态初始化里读配置」在配置链就绪之前抛异常（{@code ConfigCaches} 的类注释明确禁止
 *       静态初始化读配置）。代价是首次调用的时机决定了读到的值 —— 调用点都在基础设施链
 *       {@code ConfigCacheInitial} 之后，所以实际等价。</li>
 * </ul>
 *
 * <p><b>调用时机</b>：首次调用会读 {@code ConfigCaches}，所以必须晚于配置链的
 * {@code ConfigCacheInitial}。当前唯一的调用点是 {@code ZoneManager} 的类初始化（其字段
 * {@code zoneLoader}），而 {@code InfrastructureBootstrap} 的「区服加载」步骤排在「配置链」之后 ——
 * 这就是它能成立的原因。<b>不要在更早的静态初始化里调它</b>（会抛「配置缓存尚未初始化」）。
 *
 * <p><b>并发</b>：缓存字段 {@code volatile}；两个线程同时首次求值会得到同一个值（只读配置），
 * 没有可见性以外的副作用。
 */
public final class HeartbeatDb {

    private static volatile Boolean fromMemory;

    private HeartbeatDb() {
    }

    /** 心跳/区服状态要写的库（MEMORY 或 RESOURCE 库组的默认库）。 */
    public static Db get() {
        if (!isFromMemory()) {
            return DbManager.getInstance().getDbGroup(DbNames.RESOURCE).getDefaultDb();
        }
        DbManager manager = DbManager.getInstance();
        if (!manager.getDbGroupNameList().contains(DbNames.MEMORY)) {
            // 不能只说「没有这个库组」：读到那行日志的人不知道是哪个配置键把它打开的需求。
            throw new IllegalStateException("<HeartbeatDb> enableMemoryDb=true，但资源库里没有「"
                    + DbNames.MEMORY + "」库组（已登记=" + manager.getDbGroupNameList()
                    + "）。二选一：① commonconfig 里把 enableMemoryDb 改回 false（缺省就是 false）；"
                    + "② 在 resourceconf 的 availableDbGroups 与 logicdbsource 里补齐 " + DbNames.MEMORY
                    + " 库组。不要让它「配了但不生效」");
        }
        return manager.getDbGroup(DbNames.MEMORY).getDefaultDb();
    }

    /** 是否用内存库组（{@code enableMemoryDb}）。 */
    public static boolean isFromMemory() {
        Boolean cached = fromMemory;
        if (cached == null) {
            cached = Boolean.valueOf(ConfigCaches.common()
                    .getValueAsBoolean(CommonConfigKeys.ENABLE_MEMORY_DB_KEY.getKey(), false));
            fromMemory = cached;
        }
        return cached.booleanValue();
    }
}
